package com.adsamcik.tracker.statistics.presenter

import com.adsamcik.tracker.shared.base.time.Clock
import com.adsamcik.tracker.shared.preferences.lifecycle.CollectedDataLifecycleSnapshot
import com.adsamcik.tracker.shared.preferences.lifecycle.CollectedDataLifecycleStore
import com.adsamcik.tracker.statistics.presenter.StatsPresenterViewModel.StructuralSummary
import com.adsamcik.tracker.stats.api.repository.AmbientStepsHistoryCause
import com.adsamcik.tracker.stats.api.repository.ChartHistory
import com.adsamcik.tracker.stats.api.repository.DailySummary
import com.adsamcik.tracker.stats.api.repository.DailySummaryRepository
import com.adsamcik.tracker.stats.api.repository.StepsDailyDisplay
import com.adsamcik.tracker.stats.api.repository.StepsDailyDisplayValue
import com.adsamcik.tracker.stats.api.repository.StepsNumericSummaryRepository
import com.adsamcik.tracker.stats.api.repository.StepsNumericSummaryRequest
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

private const val WEEK_OFFSET = 6L
private const val CHART_OFFSET = 181L

/** Availability of structural evidence for the requested calendar window. */
enum class StructuralStatus { Pending, Ready, Unavailable }

/** A new generation owns the UI and callbacks after a real absence or a durable change. */
internal class StatsPages(val history: CollectedDataLifecycleSnapshot) {
	val active = MutableStateFlow(true)
}

internal data class StatsFrame(
	val status: StructuralStatus = StructuralStatus.Pending,
	val charts: StructuralSummary? = null,
	val steps: StepsDailyDisplay = StepsDailyDisplay.Materializing,
	val pages: StatsPages? = null,
	val incompleteWeek: Boolean = false,
	val retrySteps: Boolean = false,
	val chartEnded: Boolean = false,
)

/** Main-confined. One visible destination session owns admission, Paging and both products.
 * collectLatest joins cancellation before starting replacement work, including manual retry. */
internal class StatsWindow(
	private val scope: CoroutineScope,
	private val clock: Clock,
	private val lifecycle: CollectedDataLifecycleStore,
	private val daily: DailySummaryRepository,
	private val steps: StepsNumericSummaryRepository,
	private val onHistory: (CollectedDataLifecycleSnapshot) -> Unit,
	private val project: (List<DailySummary>, Long) -> StructuralSummary,
) {
	private val admission = MutableStateFlow<Any?>(null)
	private val calendar = MutableStateFlow(0L)
	private var dayGeneration = 0L
	private val chartRetry = MutableStateFlow(0L)
	private val stepRetry = MutableStateFlow(0L)
	private var frames = MutableStateFlow(StatsFrame())
	val current get() = frames.value
	private var owner: Any? = null
	private var stopClock: (() -> Unit)? = null
	private var activeWeek: StepsNumericSummaryRequest? = null

	init {
		scope.launch {
			admission.collectLatest { ticket ->
				if (ticket == null) { return@collectLatest }
				try {
					lifecycle.snapshots.distinctUntilChanged()
						.onEach { if (ticket === admission.value) {
							clear()
							onHistory(it)
						} }
						.collectLatest { durable -> admit(ticket, durable) }
				} catch (cancelled: CancellationException) {
					throw cancelled
				} catch (_: Exception) {
					if (ticket === admission.value) { clear(StructuralStatus.Unavailable) }
				}
			}
		}
	}

	class Subscription(
		val values: Flow<StatsFrame>,
		val qualify: (StatsFrame) -> StatsFrame,
		private val release: () -> Unit,
	) {
		fun close() = release()
	}

	// StatsNavGraph scopes one presenter to its Stats entry. A replacement never
	// borrows the previous entry's Paging, chart or Steps frame, even on rapid reuse.
	fun open(listenForClockChanges: ((() -> Unit) -> () -> Unit)? = null): Subscription {
		clear()
		frames = MutableStateFlow(StatsFrame())
		val token = Any()
		owner = token
		stopClock?.invoke()
		stopClock = listenForClockChanges?.invoke(::refreshToday)
		replace()
		return Subscription(
			values = frames,
			qualify = { value ->
				if (owner === token && value.pages === current.pages && (activeWeek == null || activeWeek == week())) {
					current
				} else { StatsFrame() }
			},
			release = {
				if (owner === token) {
					owner = null
					stopClock?.invoke()
					stopClock = null
					replace()
				}
			},
		)
	}

	private fun clear(status: StructuralStatus = StructuralStatus.Pending) {
		current.pages?.active?.value = false
		activeWeek = null
		frames.value = StatsFrame(status)
	}

	private fun replace() {
		clear()
		admission.value = if (owner == null) { null } else { Any() }
	}

	fun retryAdmission() = replace()

	fun retryCharts() {
		if (current.pages == null) { return replace() }
		if (current.status != StructuralStatus.Ready) { frames.value = current.copy(status = StructuralStatus.Pending) }
		chartRetry.value++
	}

	fun retrySteps() {
		if (current.pages == null) { return replace() }
		if (current.steps !is StepsDailyDisplay.Snapshot) {
			frames.value = current.copy(steps = StepsDailyDisplay.Materializing, retrySteps = true)
		}
		stepRetry.value++
	}

	fun refreshToday() {
		if (activeWeek != null && activeWeek != week()) {
			dayGeneration++
			activeWeek = null
			frames.value = StatsFrame(pages = current.pages)
		}
		calendar.value++
	}

	fun withCurrentPages(page: StatsPages?, action: () -> Unit) {
		if (page == null || page !== current.pages) { return }
		scope.launch { if (accepts(page)) { action() } }
	}

	private suspend fun admit(ticket: Any, durable: CollectedDataLifecycleSnapshot) = coroutineScope {
		// Only the singleton is observed while durable deletion precedes Room settlement.
		val history = daily.awaitHistory(durable.epoch, durable.retainedFromMs)
		currentCoroutineContext().ensureActive()
		check(history.epoch == durable.epoch && history.retainedFromMs == durable.retainedFromMs)
		val latest = lifecycle.snapshot()
		currentCoroutineContext().ensureActive()
		if (ticket !== admission.value || durable != latest) { return@coroutineScope }
		val page = StatsPages(durable)
		frames.value = StatsFrame(pages = page)
		launch {
			calendar.collectLatest {
				val zone = ZoneId.systemDefault()
				val now = clock.currentTimeMillis()
				val date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
				delay((date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - now).coerceAtLeast(1L))
				refreshToday()
			}
		}
		calendar.map { week() to dayGeneration }.distinctUntilChanged().collectLatest { (request, _) ->
			if (page !== current.pages) { return@collectLatest }
			activeWeek = request
			frames.value = StatsFrame(pages = page, retrySteps = true)
			coroutineScope {
				launch { chartRetry.collectLatest { charts(page, history, request, it) } }
				launch { stepRetry.collectLatest { display(page, history, request, it) } }
			}
		}
	}

	private fun week(): StepsNumericSummaryRequest {
		val zone = ZoneId.systemDefault()
		val today = Instant.ofEpochMilli(clock.currentTimeMillis()).atZone(zone).toLocalDate().toEpochDay()
		return StepsNumericSummaryRequest(today - WEEK_OFFSET, today, zone.id)
	}

	private suspend fun accepts(page: StatsPages, week: StepsNumericSummaryRequest? = null): Boolean {
		val durable = try {
			lifecycle.snapshot()
		} catch (cancelled: CancellationException) {
			throw cancelled
		} catch (_: Exception) {
			if (page === current.pages) {
				clear(StructuralStatus.Unavailable)
				admission.value = null
			}
			return false
		}
		currentCoroutineContext().ensureActive()
		return if (page !== current.pages || (week != null && week != activeWeek)) {
			false
		} else if (page.history != durable) {
			clear()
			false
		} else if (week != null && week != this.week()) {
			refreshToday()
			false
		} else {
			true
		}
	}


	private fun observing(page: StatsPages, request: StepsNumericSummaryRequest, id: Long, retry: Long) =
		current.pages === page && activeWeek == request && id == retry

	private suspend fun charts(page: StatsPages, history: ChartHistory, request: StepsNumericSummaryRequest, id: Long) {
		val today = request.lastEpochDayInclusive
		try {
			var received = false
			daily.observeChartWindow(today - CHART_OFFSET, today, request.fallbackCalendarZoneId).collect { read ->
				if (!accepts(page, request) || id != chartRetry.value) { return@collect }
				check(read.history.belongsTo(history))
				received = true
				frames.value = current.copy(
					chartEnded = false,
					status = if (read.available) { StructuralStatus.Ready } else { StructuralStatus.Unavailable },
					charts = project(read.days, today),
					incompleteWeek = read.incompleteDays.any { it in request.firstEpochDay..today },
				)
			}
			check(received)
			if (observing(page, request, id, chartRetry.value)) {
				frames.value = current.copy(chartEnded = true)
			}
		} catch (cancelled: CancellationException) {
			throw cancelled
		} catch (_: Exception) {
			if (observing(page, request, id, chartRetry.value)) {
				frames.value = current.copy(status = StructuralStatus.Unavailable, charts = null)
			}
		}
	}

	private suspend fun display(page: StatsPages, history: ChartHistory, request: StepsNumericSummaryRequest, id: Long) {
		var received = false
		try {
			steps.observeDisplay(request).collect { value ->
				if (!accepts(page, request) || id != stepRetry.value) { return@collect }
				if (value is StepsDailyDisplay.Snapshot) {
					value.requireWindow(history, request)
				}
				received = true
				frames.value = current.copy(steps = value, retrySteps = value.needsRetry())
			}
		} catch (cancelled: CancellationException) {
			throw cancelled
		} catch (_: Exception) {
			if (observing(page, request, id, stepRetry.value)) {
				frames.value = current.copy(steps = StepsDailyDisplay.StorageUnavailable)
			}
		}
		// A completed observer cannot deliver subsequent changes. Preserve a valid last
		// snapshot, retire the collector and offer an independent restart.
		if (observing(page, request, id, stepRetry.value)) {
			val last = (current.steps as? StepsDailyDisplay.Snapshot)?.takeIf { received }
				?: StepsDailyDisplay.StorageUnavailable
			frames.value = current.copy(steps = last, retrySteps = true)
		}
	}
}

private fun ChartHistory.belongsTo(admitted: ChartHistory) =
	epoch == admitted.epoch && retainedFromMs == admitted.retainedFromMs && revision >= admitted.revision

private fun StepsDailyDisplay.Snapshot.requireWindow(admitted: ChartHistory, request: StepsNumericSummaryRequest) {
	val stamp = checkNotNull(history)
	check(stamp.belongsTo(admitted) && stamp.revision == sourceEvidenceRevision)
	check(days.first().epochDay == request.firstEpochDay &&
		days.last().epochDay == request.lastEpochDayInclusive)
}

private fun StepsDailyDisplay.needsRetry(): Boolean =
	this !is StepsDailyDisplay.Snapshot || days.any {
		when (val day = it.value) {
			StepsDailyDisplayValue.Materializing -> true
			is StepsDailyDisplayValue.Recorded -> AmbientStepsHistoryCause.MATERIALIZING in day.causes
			is StepsDailyDisplayValue.Unavailable -> AmbientStepsHistoryCause.MATERIALIZING in day.causes
			is StepsDailyDisplayValue.Complete -> false
		}
	}
