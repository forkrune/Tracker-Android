package com.adsamcik.tracker.statistics.presenter

import androidx.paging.PagingData
import kotlinx.coroutines.flow.flow

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.adsamcik.tracker.shared.base.concurrency.DispatchersProvider
import com.adsamcik.tracker.shared.base.time.Clock
import com.adsamcik.tracker.shared.model.Trip
import com.adsamcik.tracker.shared.preferences.lifecycle.CollectedDataLifecycleStore
import com.adsamcik.tracker.shared.preferences.lifecycle.CollectedDataLifecycleSnapshot
import com.adsamcik.tracker.stats.api.repository.CellSignalRepository
import com.adsamcik.tracker.stats.api.repository.DailySummaryRepository
import com.adsamcik.tracker.stats.api.repository.SessionStatsRepository
import com.adsamcik.tracker.stats.api.repository.StepsNumericSummaryRepository
import com.adsamcik.tracker.stats.api.repository.TripPresentationRepository
import com.adsamcik.tracker.stats.api.repository.WifiObservationRepository
import com.adsamcik.tracker.stats.api.value.EpochMs
import com.adsamcik.tracker.statistics.export.GpxShareHelper
import com.adsamcik.tracker.statistics.viewmodel.CellSignalReportLoadState
import com.adsamcik.tracker.statistics.viewmodel.DayBar
import com.adsamcik.tracker.statistics.viewmodel.StatsLoadState
import com.adsamcik.tracker.statistics.viewmodel.WifiStatsLoadState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Calendar
import java.util.Locale
import javax.inject.Inject

/**
 * Hilt-compatible ViewModel that bridges the new repository layer with
 * the paging and dialog patterns the statistics UI expects.
 *
 * - Uses [TripPresentationRepository] for trip list paging and deletion.
 * - Uses [DailySummaryRepository] for weekly bar chart data.
 * - Uses [SessionStatsRepository] for summary/weekly dialog data and local UI formatting.
 * - Uses [WifiObservationRepository] for Wi-Fi summary dialog data.
 */
@HiltViewModel
class StatsPresenterViewModel @Inject constructor(
	private val tripPresentationRepository: TripPresentationRepository,
	private val sessionStatsRepository: SessionStatsRepository,
	private val dailySummaryRepository: DailySummaryRepository,
	private val stepsNumericSummaryRepository: StepsNumericSummaryRepository,
	private val wifiObservationRepository: WifiObservationRepository,
	private val cellSignalRepository: CellSignalRepository,
	private val gpxShareHelper: GpxShareHelper,
	private val sessionStatsUiFormatter: SessionStatsUiFormatter,
	private val savedStateHandle: SavedStateHandle,
	private val clock: Clock,
	private val lifecycle: CollectedDataLifecycleStore,
	private val dispatchers: DispatchersProvider,
) : ViewModel() {

	data class DateFilter(
		val startMs: Long,
		val endMs: Long,
	)

	internal class Query(val filter: DateFilter?, private var history: CollectedDataLifecycleSnapshot? = null) {
		var scroll = TripScroll()

		fun admit(next: CollectedDataLifecycleSnapshot) {
			if (history != next) { scroll = TripScroll() }
			history = next
		}
	}

	private val selection = MutableStateFlow(Query(savedStateHandle.toDateFilter()))
	internal val query = selection.asStateFlow()

	@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
	internal fun trips(page: StatsPages, selected: Query) = flow<PagingData<StatsRow>> {
		val current = java.util.concurrent.atomic.AtomicReference<TripSource?>()
		val filter = selected.filter
		val scroll = selected.scroll
		val pager = Pager(
			config = PagingConfig(pageSize = 20, prefetchDistance = 5, initialLoadSize = 40, enablePlaceholders = false),
			initialKey = scroll.anchor?.let { (it.position - 20).coerceAtLeast(0) },
		) {
			val raw = if (filter == null) { tripPresentationRepository.getPagedTrips() } else {
				tripPresentationRepository.getPagedTripsOverlapping(filter.startMs, filter.endMs)
			}
			TripSource(raw, scroll) { source, action ->
				windows.withCurrentPages(page) {
					if (selection.value === selected && current.get() === source && !source.invalid && !raw.invalid) {
						action()
					}
				}
			}.also { current.set(it) }
		}
		emitAll(page.active.flatMapLatest { visible ->
			if (!visible) { emptyFlow() } else { pager.flow.onCompletion { current.getAndSet(null)?.invalidate() } }
		})
	}

	private val _summaryStatsState = MutableStateFlow<StatsLoadState>(StatsLoadState.Idle)
	val summaryStatsState: StateFlow<StatsLoadState> = _summaryStatsState.asStateFlow()

	private val _weeklyStatsState = MutableStateFlow<StatsLoadState>(StatsLoadState.Idle)
	val weeklyStatsState: StateFlow<StatsLoadState> = _weeklyStatsState.asStateFlow()

	private val _wifiStatsState = MutableStateFlow<WifiStatsLoadState>(WifiStatsLoadState.Idle)
	val wifiStatsState: StateFlow<WifiStatsLoadState> = _wifiStatsState.asStateFlow()

	private val _cellSignalReportState =
		MutableStateFlow<CellSignalReportLoadState>(CellSignalReportLoadState.Idle)
	val cellSignalReportState: StateFlow<CellSignalReportLoadState> =
		_cellSignalReportState.asStateFlow()

	internal data class StructuralSummary(
		val weeklyBars: List<DayBar>,
		val heatmapData: Map<LocalDate, Float>,
	)

	internal val windows by lazy {
		StatsWindow(viewModelScope, clock, lifecycle, dailySummaryRepository, stepsNumericSummaryRepository,
			onHistory = { selection.value.admit(it) }) { days, today ->
			StructuralSummary(buildWeeklyBars(days, today), buildHeatmapData(days))
		}
	}

	private fun buildWeeklyBars(
		summaries: List<com.adsamcik.tracker.stats.api.repository.DailySummary>,
		todayEpochDay: Long,
	): List<DayBar> {
		val fromDay = todayEpochDay - 6
		val summaryMap = summaries.associateBy { it.dayEpoch }
		val dayFormatter = DateTimeFormatter.ofPattern("EEE")
		return (0L..6L).map { offset ->
			val epochDay = fromDay + offset
			val date = LocalDate.ofEpochDay(epochDay)
			DayBar(
				dayLabel = date.format(dayFormatter),
				distanceM = summaryMap[epochDay]?.totalDistance?.raw ?: 0f,
				epochDay = epochDay,
				sessionCount = summaryMap[epochDay]?.tripCount ?: 0,
				durationMs = summaryMap[epochDay]?.totalDuration?.raw ?: 0L,
				hasMeasuredDistance = summaryMap[epochDay]?.hasMeasuredDistance == true,
				distanceIsPartial = summaryMap[epochDay]?.distanceIsPartial == true,
			)
		}
	}

	private fun buildHeatmapData(
		summaries: List<com.adsamcik.tracker.stats.api.repository.DailySummary>,
	): Map<LocalDate, Float> {
		if (summaries.isEmpty()) {
			return emptyMap()
		}
		val maxDistance = summaries.maxOf { it.totalDistance.raw }.coerceAtLeast(1f)
		val maxDuration = summaries.maxOf { it.totalDuration.raw }.coerceAtLeast(1L)
		return summaries.associate { summary ->
			val distanceIntensity = summary.totalDistance.raw / maxDistance
			val durationIntensity = summary.totalDuration.raw.toFloat() / maxDuration.toFloat()
			val intensity = maxOf(distanceIntensity, durationIntensity)
			LocalDate.ofEpochDay(summary.dayEpoch) to intensity.coerceIn(0f, 1f)
		}
	}

	/**
	 * Load summary statistics from repository and format them for the summary dialog.
	 */
	fun loadSummaryStats() {
		viewModelScope.launch {
			_summaryStatsState.value = StatsLoadState.Loading
			sessionStatsRepository.getAllTime().fold(
				ifLeft = { error -> _summaryStatsState.value = StatsLoadState.Error(error.message) },
				ifRight = { snapshot ->
					_summaryStatsState.value = StatsLoadState.Success(
						sessionStatsUiFormatter.formatSummary(snapshot),
					)
				},
			)
		}
	}

	/**
	 * Load weekly statistics from repository and format them for the weekly dialog.
	 */
	fun loadWeeklyStats() {
		viewModelScope.launch {
			_weeklyStatsState.value = StatsLoadState.Loading
			val now = clock.currentTimeMillis()
			val weekAgo = Calendar.getInstance(Locale.getDefault()).apply {
				timeInMillis = now
				add(Calendar.WEEK_OF_MONTH, -1)
			}.timeInMillis
			sessionStatsRepository.getBetween(EpochMs(weekAgo), EpochMs(now)).fold(
				ifLeft = { error -> _weeklyStatsState.value = StatsLoadState.Error(error.message) },
				ifRight = { snapshot ->
					_weeklyStatsState.value = StatsLoadState.Success(
						sessionStatsUiFormatter.formatWeekly(snapshot),
					)
				},
			)
		}
	}

	fun loadWifiStats() {
		viewModelScope.launch {
			_wifiStatsState.value = WifiStatsLoadState.Loading
			wifiObservationRepository.getStatsSummary().fold(
				ifLeft = { error ->
					_wifiStatsState.value = WifiStatsLoadState.Error(error.message)
				},
				ifRight = { summary ->
					_wifiStatsState.value = if (summary.totalScans == 0L && summary.uniqueNetworks == 0L) {
						WifiStatsLoadState.Empty
					} else {
						WifiStatsLoadState.Success(summary)
					}
				},
			)
		}
	}

	fun loadCellSignalReport() {
		viewModelScope.launch {
			_cellSignalReportState.value = CellSignalReportLoadState.Loading
			cellSignalRepository.getReport().fold(
				ifLeft = { error ->
					_cellSignalReportState.value = CellSignalReportLoadState.Error(error.message)
				},
				ifRight = { report ->
					_cellSignalReportState.value = if (report.totalSamples == 0L) {
						CellSignalReportLoadState.Empty
					} else {
						CellSignalReportLoadState.Success(report)
					}
				},
			)
		}
	}

	/**
	 * Export a trip from the stats list as GPX and open the share sheet.
	 */
	fun exportTripGpx(context: Context, trip: Trip) {
		viewModelScope.launch {
			gpxShareHelper.exportAndShare(
				context = context,
				tripId = trip.id,
				startTimeMs = trip.startTimeMs,
				endTimeMs = trip.endTimeMs,
			)
		}
	}

	fun deleteTrip(tripId: Long) {
		viewModelScope.launch {
			tripPresentationRepository.deleteTrip(tripId)
		}
	}

	fun setDateRange(startMs: Long, endMs: Long) {
		val next = DateFilter(startMs, endMs)
		if (selection.value.filter != next) { selection.value = Query(next, windows.current.pages?.history) }
		savedStateHandle[KEY_DATE_FILTER_START_MS] = startMs
		savedStateHandle[KEY_DATE_FILTER_END_MS] = endMs
	}

	fun clearDateRange() {
		if (selection.value.filter != null) { selection.value = Query(null, windows.current.pages?.history) }
		savedStateHandle[KEY_DATE_FILTER_START_MS] = null
		savedStateHandle[KEY_DATE_FILTER_END_MS] = null
	}

	private fun SavedStateHandle.toDateFilter(): DateFilter? {
		val startMs = get<Long>(KEY_DATE_FILTER_START_MS) ?: return null
		val endMs = get<Long>(KEY_DATE_FILTER_END_MS) ?: return null
		return DateFilter(startMs = startMs, endMs = endMs)
	}

	companion object {
		private const val KEY_DATE_FILTER_START_MS = "stats_date_filter_start_ms"
		private const val KEY_DATE_FILTER_END_MS = "stats_date_filter_end_ms"
	}
}

/** The presenter retains one in-memory position, never a page or a trip payload. */
class TripScroll {
	internal data class Anchor(val id: Long, val position: Int, val offset: Int)
	@Volatile internal var anchor: Anchor? = null
}

/** A trip and its absolute position with actions bound to the source that loaded it. */
class StatsRow(
	val trip: Trip,
	val position: Int = 0,
	val source: Any? = null,
	val act: (() -> Unit) -> Unit = { it() },
)

/** Stamp at load time, before a replacement source can supply another generation. */
private class TripSource(
	private val raw: PagingSource<Int, Trip>,
	private val scroll: TripScroll,
	private val dispatch: (TripSource, () -> Unit) -> Unit,
) : PagingSource<Int, StatsRow>() {
	init {
		registerInvalidatedCallback { raw.invalidate() }
		raw.registerInvalidatedCallback { invalidate() }
	}

	override fun getRefreshKey(state: PagingState<Int, StatsRow>): Int? {
		// Paging's last access hint can be several rows ahead of the first visible trip.
		val position = scroll.anchor?.position
			?: state.anchorPosition?.let { state.closestItemToPosition(it)?.position }
			?: return null
		return (position - state.config.initialLoadSize / 2).coerceAtLeast(0)
	}

	override suspend fun load(params: LoadParams<Int>): LoadResult<Int, StatsRow> =
		when (val page = raw.load(params)) {
			is LoadResult.Invalid -> LoadResult.Invalid()
			is LoadResult.Error -> LoadResult.Error(page.throwable)
			is LoadResult.Page -> {
				val first = page.itemsBefore.takeIf { it >= 0 } ?: when (params) {
					is LoadParams.Prepend -> (params.key - page.data.size).coerceAtLeast(0)
					else -> params.key ?: 0
				}
				LoadResult.Page(page.data.mapIndexed { index, trip ->
					StatsRow(trip, first + index, this) { action -> dispatch(this, action) }
				}, page.prevKey, page.nextKey, page.itemsBefore, page.itemsAfter)
			}
		}
}
