package com.adsamcik.tracker.statistics.presenter

import arrow.core.left
import arrow.core.right
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.paging.PagingSource
import com.adsamcik.tracker.shared.base.concurrency.DefaultDispatchersProvider
import com.adsamcik.tracker.shared.base.concurrency.DispatchersProvider
import com.adsamcik.tracker.shared.base.concurrency.TestDispatchersProvider
import com.adsamcik.tracker.shared.base.time.Clock
import com.adsamcik.tracker.shared.base.time.FixedClock
import com.adsamcik.tracker.shared.model.Trip
import com.adsamcik.tracker.shared.preferences.lifecycle.CollectedDataLifecycleSnapshot
import com.adsamcik.tracker.shared.preferences.lifecycle.CollectedDataLifecycleStore
import com.adsamcik.tracker.stats.api.error.StatsError
import com.adsamcik.tracker.stats.api.repository.ChartHistory
import com.adsamcik.tracker.stats.api.repository.DailyChartWindow
import com.adsamcik.tracker.stats.api.repository.DailySummary
import com.adsamcik.tracker.stats.api.repository.DailySummaryRepository
import com.adsamcik.tracker.stats.api.repository.SessionStatsRepository
import com.adsamcik.tracker.stats.api.repository.SessionStatsSnapshot
import com.adsamcik.tracker.stats.api.repository.StepsNumericDay
import com.adsamcik.tracker.stats.api.repository.StepsDailyDisplay
import com.adsamcik.tracker.stats.api.repository.StepsDailyDisplayDay
import com.adsamcik.tracker.stats.api.repository.StepsDailyDisplayValue
import com.adsamcik.tracker.stats.api.repository.StepsNumericSummary
import com.adsamcik.tracker.stats.api.repository.StepsNumericSummaryBatch
import com.adsamcik.tracker.stats.api.repository.StepsNumericSummaryRepository
import com.adsamcik.tracker.stats.api.repository.StepsNumericSummaryRequest
import com.adsamcik.tracker.stats.api.repository.StepsNumericUnverifiableReason
import com.adsamcik.tracker.stats.api.repository.TripPresentationRepository
import com.adsamcik.tracker.stats.api.repository.WifiObservationRepository
import com.adsamcik.tracker.stats.api.repository.WifiObservationStatsSummary
import com.adsamcik.tracker.stats.api.value.DistanceM
import com.adsamcik.tracker.stats.api.value.DurationMs
import com.adsamcik.tracker.stats.api.value.EpochMs
import com.adsamcik.tracker.statistics.data.Stat
import com.adsamcik.tracker.statistics.export.GpxShareHelper
import com.adsamcik.tracker.statistics.viewmodel.StatsLoadState
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.Instant
import java.util.TimeZone

@OptIn(ExperimentalCoroutinesApi::class)
internal class StatsPresenterViewModelSessionStatsTest : SessionStatsFixture() {
	@Test
	fun `loadSummaryStats maps snapshot through formatter`() = runManagedTest {
		val snapshot = sampleSnapshot()
		val sessionStatsRepository = FakeSessionStatsRepository(
			allTimeResult = snapshot.right(),
			betweenResult = StatsError.DatabaseError("unused").left(),
		)
		val stats = listOf(
			Stat(
				nameRes = 1,
				iconRes = 2,
				displayType = com.adsamcik.tracker.statistics.detail.StatisticDisplayType.INFORMATION,
				data = "summary",
			),
		)
		every { sessionStatsUiFormatter.formatSummary(snapshot) } returns stats

		val viewModel = createViewModel(sessionStatsRepository = sessionStatsRepository)
		runCurrent()

		viewModel.loadSummaryStats()
		runCurrent()

		viewModel.summaryStatsState.value shouldBe StatsLoadState.Success(stats)
		sessionStatsRepository.allTimeCalls shouldBe 1
		verify(exactly = 1) { sessionStatsUiFormatter.formatSummary(snapshot) }
	}

	@Test
	fun `loadWeeklyStats maps repository error and requests a week window`() = runManagedTest {
		val sessionStatsRepository = FakeSessionStatsRepository(
			allTimeResult = sampleSnapshot().right(),
			betweenResult = StatsError.DatabaseError("weekly failure").left(),
		)
		val now = System.currentTimeMillis()
		val viewModel = createViewModel(
			sessionStatsRepository = sessionStatsRepository,
			clock = FixedClock(now),
		)
		runCurrent()

		viewModel.loadWeeklyStats()
		runCurrent()

		viewModel.weeklyStatsState.value shouldBe StatsLoadState.Error("weekly failure")
		assertTrue(sessionStatsRepository.capturedFrom != null)
		assertTrue(sessionStatsRepository.capturedTo != null)
		assertTrue(sessionStatsRepository.capturedFrom!!.raw < sessionStatsRepository.capturedTo!!.raw)
		sessionStatsRepository.capturedTo!!.raw shouldBe now
		val windowMs = sessionStatsRepository.capturedTo!!.raw - sessionStatsRepository.capturedFrom!!.raw
		val minimumWeekMs = 6L * 24L * 60L * 60L * 1000L
		val maximumWeekMs = 8L * 24L * 60L * 60L * 1000L
		assertTrue(windowMs in minimumWeekMs..maximumWeekMs)
		sessionStatsRepository.betweenCalls shouldBe 1
	}

	@Test
	fun `weekly display preserves each saved day and never polls a strict total`() = runManagedTest {
		val today = LocalDate.of(2026, 9, 3)
		val expected = StepsDailyDisplay.Snapshot(8L, (today.toEpochDay() - 6L..today.toEpochDay()).map { day ->
			StepsDailyDisplayDay(day, when (day) {
				today.toEpochDay() -> StepsDailyDisplayValue.Recorded(42L,
					setOf(com.adsamcik.tracker.stats.api.repository.AmbientStepsHistoryCause.PARTIAL_COVERAGE))
				today.toEpochDay() - 1L -> StepsDailyDisplayValue.Complete(100L)
				else -> StepsDailyDisplayValue.Unavailable(StepsNumericUnverifiableReason.NOT_CAPTURED)
			})
		})
		stepsNumericSummaryRepository.displayResult = expected.copy(history = room.copy(revision = expected.sourceEvidenceRevision))
		val clock = FixedClock(today.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())
		val viewModel = createViewModel(clock = clock, dispatchers = TestDispatchersProvider(testDispatcher))
		val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { viewModel.windows.open().collectUntilCancelled() }
		runCurrent()
		viewModel.windows.current.steps shouldBe stepsNumericSummaryRepository.displayResult
		stepsNumericSummaryRepository.displayRequests.size shouldBe 1
		stepsNumericSummaryRepository.readRequests shouldBe emptyList()
		collector.cancelAndJoin()
	}

	@Test
	fun `Location-only daily summaries keep saved distance and duration beside missing Steps`() = runManagedTest {
		val today = LocalDate.now().toEpochDay()
		val expected = StepsDailyDisplay.Snapshot(3L, (today - 6L..today).map {
			StepsDailyDisplayDay(it, StepsDailyDisplayValue.Unavailable(StepsNumericUnverifiableReason.NOT_CAPTURED))
		})
		stepsNumericSummaryRepository.displayResult = expected.copy(history = room.copy(revision = expected.sourceEvidenceRevision))
		dailySummariesFlow.value = listOf(DailySummary(today, DistanceM(304f), DurationMs(57_000L),
			1, DurationMs(57_000L)))
		val viewModel = createViewModel()
		val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { viewModel.windows.open().collectUntilCancelled() }
		runCurrent()
		val todayBar = requireNotNull(viewModel.windows.current.charts).weeklyBars.single { it.epochDay == today }
		todayBar.distanceM shouldBe 304f
		todayBar.durationMs shouldBe 57_000L
		todayBar.sessionCount shouldBe 1
		viewModel.windows.current.steps shouldBe stepsNumericSummaryRepository.displayResult
		stepsNumericSummaryRepository.readRequests shouldBe emptyList()
		collector.cancelAndJoin()
	}

	@Test
	fun `weekly bars react when daily summaries arrive after init`() = runManagedTest {
		val todayEpochDay = java.time.LocalDate.now().toEpochDay()
		val viewModel = createViewModel()
		val summaryCollector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
			viewModel.windows.open().collectUntilCancelled()
		}
		runCurrent()

		dailySummariesFlow.value = listOf(
			DailySummary(
				dayEpoch = todayEpochDay,
				totalDistance = DistanceM(394f),
				totalDuration = DurationMs(600_000L),
				tripCount = 1,
				activeTrackingDuration = DurationMs(0L),
			),
		)
		runCurrent()

		requireNotNull(viewModel.windows.current.charts).weeklyBars.last().distanceM shouldBe 394f
		viewModel.windows.current.steps shouldBe StepsNumericSummary.Unverifiable(
			StepsNumericUnverifiableReason.NOT_CAPTURED,
		).displayFor(stepsNumericSummaryRepository.requests.single())
		requireNotNull(viewModel.windows.current.charts).weeklyBars.last().sessionCount shouldBe 1
		requireNotNull(viewModel.windows.current.charts).weeklyBars.last().durationMs shouldBe 600_000L
		requireNotNull(viewModel.windows.current.charts).heatmapData[java.time.LocalDate.ofEpochDay(todayEpochDay)] shouldBe 1f
		summaryCollector.cancelAndJoin()
	}

	@Test
	fun `weekly Steps observes one exact seven day qualified window`() = runManagedTest {
		val today = LocalDate.of(2026, 9, 3)
		val expected = StepsNumericSummary.Ready(
			days = (today.toEpochDay() - 6L..today.toEpochDay()).map { epochDay ->
				StepsNumericDay(epochDay = epochDay, steps = epochDay - today.toEpochDay() + 6L)
			},
		)
		stepsNumericSummaryRepository.result = expected
		val clock = FixedClock(
			today.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
		)

		val viewModel = createViewModel(clock = clock)
		val summaryCollector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
			viewModel.windows.open().collectUntilCancelled()
		}
		runCurrent()

		viewModel.windows.current.steps shouldBe expected.displayFor(stepsNumericSummaryRepository.requests.single())
		val expectedRequest = StepsNumericSummaryRequest(
			firstEpochDay = today.toEpochDay() - 6L,
			lastEpochDayInclusive = today.toEpochDay(),
			fallbackCalendarZoneId = ZoneId.systemDefault().id,
		)
		stepsNumericSummaryRepository.requests shouldBe listOf(expectedRequest)
		stepsNumericSummaryRepository.readRequests shouldBe emptyList()

		summaryCollector.cancelAndJoin()
		runCurrent()
		stepsNumericSummaryRepository.cancelledRequests shouldBe listOf(expectedRequest)
		viewModel.windows.current.steps shouldBe StepsDailyDisplay.Materializing
	}

	@Test
	fun `weekly Steps settles without a daily summary emission`() = runManagedTest {
		val today = LocalDate.of(2026, 9, 3)
		val clock = FixedClock(
			today.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
		)
		stepsNumericSummaryRepository.result = StepsNumericSummary.Materializing
		val viewModel = createViewModel(clock = clock)
		val summaryCollector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
			viewModel.windows.open().collectUntilCancelled()
		}
		runCurrent()

		viewModel.windows.current.steps shouldBe StepsDailyDisplay.Materializing
		dailySummariesFlow.value shouldBe emptyList()

		val settled = StepsNumericSummary.Ready(
			days = (today.toEpochDay() - 6L..today.toEpochDay()).map { epochDay ->
				StepsNumericDay(epochDay = epochDay, steps = 1L)
			},
		)
		stepsNumericSummaryRepository.result = settled
		runCurrent()

		viewModel.windows.current.steps shouldBe settled.displayFor(stepsNumericSummaryRepository.requests.single())
		dailySummariesFlow.value shouldBe emptyList()
		stepsNumericSummaryRepository.requests.size shouldBe 1
		stepsNumericSummaryRepository.readRequests shouldBe emptyList()
		summaryCollector.cancelAndJoin()
	}

	@Test
	fun `distance-only today summary still produces visible daily activity state`() = runManagedTest {
		val todayEpochDay = java.time.LocalDate.now().toEpochDay()
		val viewModel = createViewModel()
		subscribeCharts(viewModel)
		runCurrent()

		dailySummariesFlow.value = listOf(
			DailySummary(
				dayEpoch = todayEpochDay,
				totalDistance = DistanceM(304.06f),
				totalDuration = DurationMs(57_000L),
				tripCount = 1,
				activeTrackingDuration = DurationMs(57_000L),
			),
		)
		runCurrent()

		val todayBar = requireNotNull(viewModel.windows.current.charts).weeklyBars.last()
		todayBar.distanceM shouldBe 304.06f
		todayBar.sessionCount shouldBe 1
		todayBar.durationMs shouldBe 57_000L
		requireNotNull(viewModel.windows.current.charts).heatmapData[java.time.LocalDate.ofEpochDay(todayEpochDay)] shouldBe 1f
	}

	@Test
	fun `date filter survives ViewModel recreation`() = runManagedTest {
		val savedStateHandle = SavedStateHandle()
		val firstViewModel = createViewModel(savedStateHandle = savedStateHandle)
		runCurrent()

		firstViewModel.setDateRange(startMs = 100L, endMs = 200L)
		val recreatedViewModel = createViewModel(savedStateHandle = savedStateHandle)
		runCurrent()

		recreatedViewModel.query.value.filter shouldBe StatsPresenterViewModel.DateFilter(
			startMs = 100L,
			endMs = 200L,
		)
	}

	@Test
	fun `today window advances across midnight without recreating ViewModel`() = runManagedTest {
		val initialDate = LocalDate.of(2026, 7, 21)
		val initialTimeMs = initialDate.atTime(23, 59, 59)
			.atZone(ZoneId.systemDefault())
			.toInstant()
			.toEpochMilli()
		val clock = FixedClock(initialTimeMs)
		val viewModel = createViewModel(
			clock = clock,
			dispatchers = TestDispatchersProvider(testDispatcher),
		)
		val summaryCollector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
			viewModel.windows.open().collectUntilCancelled()
		}
		runCurrent()

		requireNotNull(viewModel.windows.current.charts).weeklyBars.last().epochDay shouldBe initialDate.toEpochDay()
		val initialRequest = StepsNumericSummaryRequest(
			firstEpochDay = initialDate.toEpochDay() - 6L,
			lastEpochDayInclusive = initialDate.toEpochDay(),
			fallbackCalendarZoneId = ZoneId.systemDefault().id,
		)
		stepsNumericSummaryRepository.requests shouldBe listOf(initialRequest)

		clock.advance(2_000L)
		advanceTimeBy(1_000L)
		runCurrent()

		requireNotNull(viewModel.windows.current.charts).weeklyBars.last().epochDay shouldBe initialDate.plusDays(1).toEpochDay()
		stepsNumericSummaryRepository.requests shouldBe listOf(
			initialRequest,
			StepsNumericSummaryRequest(
				firstEpochDay = initialDate.toEpochDay() - 5L,
				lastEpochDayInclusive = initialDate.plusDays(1).toEpochDay(),
				fallbackCalendarZoneId = ZoneId.systemDefault().id,
			),
		)
		stepsNumericSummaryRepository.cancelledRequests shouldBe listOf(initialRequest)
		summaryCollector.cancelAndJoin()
		runCurrent()
		stepsNumericSummaryRepository.cancelledRequests shouldBe stepsNumericSummaryRepository.requests
		viewModel.windows.current.steps shouldBe StepsDailyDisplay.Materializing
		runCurrent()
	}

	@Test
	fun `resume refreshes a changed zone even when the calendar date is unchanged`() = runManagedTest {
		val originalZone = TimeZone.getDefault()
		TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
		val clock = FixedClock(Instant.parse("2026-01-01T20:00:00Z").toEpochMilli())
		val viewModel = createViewModel(clock = clock, dispatchers = TestDispatchersProvider(testDispatcher))
		val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
			viewModel.windows.open().collectUntilCancelled()
		}
		try {
			runCurrent()
			val original = stepsNumericSummaryRepository.displayRequests.single()
			TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
			viewModel.windows.refreshToday()
			runCurrent()
			val refreshed = stepsNumericSummaryRepository.displayRequests.last()
			refreshed.lastEpochDayInclusive shouldBe original.lastEpochDayInclusive
			refreshed.fallbackCalendarZoneId shouldBe "America/New_York"
			stepsNumericSummaryRepository.cancelledRequests shouldBe listOf(original)
			viewModel.windows.refreshToday()
			runCurrent()
			stepsNumericSummaryRepository.displayRequests.size shouldBe 2
			verify(exactly = 2) { dailySummaryRepository.observeChartWindow(any(), any(), any()) }
		} finally {
			collector.cancelAndJoin()
			TimeZone.setDefault(originalZone)
		}
	}

	@Test
	fun `resume refreshes the displayed day and schedules midnight in the new zone`() = runManagedTest {
		val originalZone = TimeZone.getDefault()
		TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
		val clock = FixedClock(Instant.parse("2026-01-01T00:30:00Z").toEpochMilli())
		val viewModel = createViewModel(clock = clock, dispatchers = TestDispatchersProvider(testDispatcher))
		val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
			viewModel.windows.open().collectUntilCancelled()
		}
		try {
			runCurrent()
			TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
			viewModel.windows.refreshToday()
			runCurrent()
			val previousDay = LocalDate.of(2025, 12, 31).toEpochDay()
			stepsNumericSummaryRepository.displayRequests.last().lastEpochDayInclusive shouldBe previousDay
			requireNotNull(viewModel.windows.current.charts).weeklyBars.last().epochDay shouldBe previousDay
			val untilLocalMidnightMs = 4L * 60L * 60L * 1000L + 30L * 60L * 1000L
			clock.advance(untilLocalMidnightMs)
			advanceTimeBy(untilLocalMidnightMs)
			runCurrent()
			stepsNumericSummaryRepository.displayRequests.last().lastEpochDayInclusive shouldBe previousDay + 1L
			requireNotNull(viewModel.windows.current.charts).weeklyBars.last().epochDay shouldBe previousDay + 1L
			stepsNumericSummaryRepository.displayRequests.size shouldBe 3
		} finally {
			collector.cancelAndJoin()
			TimeZone.setDefault(originalZone)
		}
	}
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class StatsWindowLifecycleTest : SessionStatsFixture() {
	@Test
	fun `report presenters never admit Statistics work`() = runManagedTest {
		createViewModel().windows.refreshToday()
		runCurrent()
		verify(exactly = 0) { dailySummaryRepository.observeChartWindow(any(), any(), any()) }
		stepsNumericSummaryRepository.displayRequests.size shouldBe 0
		histories.subscriptionCount.value shouldBe 0
	}

	@Test
	fun `two charts share one read and sixty hidden changes require just one fresh snapshot`() = runManagedTest {
		val day = LocalDate.of(2026, 9, 3)
		val today = day.toEpochDay()
		val clock = FixedClock(day.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
		var reads = 0
		every { dailySummaryRepository.observeChartWindow(today - 181L, today, any()) } returns flow {
			dailySummariesFlow.collect {
				reads++
				emit(DailyChartWindow(room, it, true))
			}
		}
		val vm = createViewModel(clock = clock)
		val first = subscribeCharts(vm)
		val second = subscribeCharts(vm)
		runCurrent()
		reads shouldBe 1
		dailySummariesFlow.subscriptionCount.value shouldBe 1
		first.cancelAndJoin()
		runCurrent()
		dailySummariesFlow.subscriptionCount.value shouldBe 1
		second.cancelAndJoin()
		runCurrent()
		dailySummariesFlow.subscriptionCount.value shouldBe 0
		vm.windows.current.charts shouldBe null
		repeat(60) { index ->
			dailySummariesFlow.value = listOf(
				DailySummary(today, DistanceM(index.toFloat()), DurationMs(100L), 1, DurationMs(90L),
					distanceIsPartial = true),
			)
			runCurrent()
		}
		reads shouldBe 1
		val resumed = subscribeCharts(vm)
		runCurrent()
		reads shouldBe 2
		val snapshot = requireNotNull(vm.windows.current.charts)
		snapshot.weeklyBars.last().distanceM shouldBe 59f
		snapshot.weeklyBars.last().distanceIsPartial shouldBe true
		snapshot.heatmapData[day] shouldBe 1f
		resumed.cancelAndJoin()
		runCurrent()
		dailySummariesFlow.value = emptyList()
		vm.windows.current.charts shouldBe null
		val cleared = subscribeCharts(vm)
		runCurrent()
		requireNotNull(vm.windows.current.charts).heatmapData.isEmpty() shouldBe true
		requireNotNull(vm.windows.current.charts).weeklyBars.none { it.hasMeasuredDistance } shouldBe true
		cleared.cancelAndJoin()
	}

	@Test
	fun `stopping during an unfinished read cancels it and resumes with a new snapshot`() = runManagedTest {
		val pending = CompletableDeferred<List<DailySummary>>()
		var cancelled = false
		var subscriptions = 0
		every { dailySummaryRepository.observeChartWindow(any(), any(), any()) } returns flow {
			if (++subscriptions == 1) {
				try {
					emit(DailyChartWindow(room, pending.await(), true))
				} finally {
					cancelled = true
				}
			} else {
				emit(DailyChartWindow(room, emptyList(), true))
			}
		}
		val vm = createViewModel()
		val first = subscribeCharts(vm)
		runCurrent()
		subscriptions shouldBe 1
		first.cancelAndJoin()
		runCurrent()
		cancelled shouldBe true
		vm.windows.current.charts shouldBe null
		val next = subscribeCharts(vm)
		runCurrent()
		subscriptions shouldBe 2
		requireNotNull(vm.windows.current.charts).weeklyBars.size shouldBe 7
		next.cancelAndJoin()
	}

	@Test
	fun `first demand after a hidden midnight reads the new day without an extra refresh`() = runManagedTest {
		val day = LocalDate.of(2026, 9, 3)
		val clock = FixedClock(day.atTime(23, 59, 59).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
		val vm = createViewModel(clock = clock)
		val old = subscribeCharts(vm)
		runCurrent()
		old.cancelAndJoin()
		runCurrent()
		clock.advance(2_000L)
		advanceTimeBy(2_000L)
		runCurrent()
		verify(exactly = 1) { dailySummaryRepository.observeChartWindow(any(), any(), any()) }
		val fresh = subscribeCharts(vm)
		runCurrent()
		requireNotNull(vm.windows.current.charts).weeklyBars.last().epochDay shouldBe day.plusDays(1).toEpochDay()
		verify(exactly = 2) { dailySummaryRepository.observeChartWindow(any(), any(), any()) }
		fresh.cancelAndJoin()
	}

	@Test
	fun `retry cancels a silent window and recovers from failure without restarting Steps`() = runManagedTest {
		var attempts = 0
		var cancelled = false
		every { dailySummaryRepository.observeChartWindow(any(), any(), any()) } returns flow {
			when (++attempts) {
				1 -> try {
					kotlinx.coroutines.awaitCancellation()
				} finally {
					cancelled = true
				}
				2 -> error("read unavailable")
				3 -> Unit // Completed before any qualified result
				else -> emit(DailyChartWindow(room, emptyList(), true))
			}
		}
		val window = createViewModel().windows
		val owner = window.open()
		backgroundScope.launch { owner.collectUntilCancelled() }
		runCurrent()
		window.current.status shouldBe StructuralStatus.Pending
		assertTrue(window.current.steps is StepsDailyDisplay.Snapshot)
		repeat(2) {
			window.retryCharts()
			runCurrent()
			cancelled shouldBe true
			window.current.status shouldBe StructuralStatus.Unavailable
			assertTrue(window.current.steps is StepsDailyDisplay.Snapshot)
		}
		window.retryCharts()
		runCurrent()
		window.current.status shouldBe StructuralStatus.Ready
		window.current.charts?.heatmapData shouldBe emptyMap<LocalDate, Float>()
		stepsNumericSummaryRepository.displayRequests.size shouldBe 1
		owner.close()
	}

	@Test
	fun `superseded owner cannot close a new session and no gap restart cannot replay erased products`() = runManagedTest {
		val day = LocalDate.now().toEpochDay()
		dailySummariesFlow.value = listOf(DailySummary(day, DistanceM(42f), DurationMs(10), 1, DurationMs(5)))
		stepsNumericSummaryRepository.result = StepsNumericSummary.Ready(
			(day - 6..day).map { StepsNumericDay(it, 42L) },
		)
		val window = createViewModel().windows
		val first = window.open()
		val second = window.open()
		backgroundScope.launch { first.collectUntilCancelled() }
		backgroundScope.launch { second.collectUntilCancelled() }
		runCurrent()
		window.current.charts?.weeklyBars?.last()?.distanceM shouldBe 42f
		dailySummariesFlow.subscriptionCount.value shouldBe 1
		stepsNumericSummaryRepository.displayRequests.size shouldBe 1
		first.close()
		runCurrent()
		dailySummariesFlow.subscriptionCount.value shouldBe 1
		val oldPage = requireNotNull(window.current.pages)
		second.close()
		oldPage.active.value shouldBe false
		window.current shouldBe StatsFrame()
		// No scheduler drain before the new owner attaches.
		histories.value = CollectedDataLifecycleSnapshot(1, 100L)
		room = ChartHistory(1L, 100L, 1L)
		dailySummariesFlow.value = emptyList()
		stepsNumericSummaryRepository.result = StepsNumericSummary.Materializing
		val next = window.open()
		val frames = mutableListOf<StatsFrame>()
		backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { next.values.collect { frames += it } }
		runCurrent()
		assertTrue(frames.isNotEmpty())
		assertTrue(frames.all { it.steps == StepsDailyDisplay.Materializing && it.charts?.heatmapData.isNullOrEmpty() })
		window.current.status shouldBe StructuralStatus.Ready
		stepsNumericSummaryRepository.displayRequests.size shouldBe 2
		next.close()
		runCurrent()
		histories.subscriptionCount.value shouldBe 0
		dailySummariesFlow.subscriptionCount.value shouldBe 0
	}

	@Test
	fun `only the newest owner admits and retry waits for cancellation without duplicate reads`() = runManagedTest {
		var calls = 0
		val retiring = CompletableDeferred<Unit>()
		coEvery { dailySummaryRepository.awaitHistory(any(), any()) } coAnswers {
			if (++calls == 1) {
				try {
					kotlinx.coroutines.awaitCancellation()
				} finally {
					kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { retiring.await() }
				}
			}
			room
		}
		val window = createViewModel().windows
		val a = window.open()
		val b = window.open()
		runCurrent()
		window.retryAdmission()
		runCurrent()
		calls shouldBe 1
		window.current.pages shouldBe null
		retiring.complete(Unit)
		runCurrent()
		calls shouldBe 2
		window.current.status shouldBe StructuralStatus.Ready
		stepsNumericSummaryRepository.displayRequests.size shouldBe 1
		dailySummariesFlow.subscriptionCount.value shouldBe 1
		a.close()
		b.close()
	}

	@Test
	fun `durable erase clears pages and actions while Room alone settles without a second preference write`() = runManagedTest {
		val settlement = MutableStateFlow<ChartHistory?>(room)
		coEvery { dailySummaryRepository.awaitHistory(any(), any()) } coAnswers {
			val epoch = firstArg<Long>()
			checkNotNull(settlement.first { it?.epoch == epoch })
		}
		val window = createViewModel().windows
		val owner = window.open()
		runCurrent()
		val old = requireNotNull(window.current.pages)
		var actions = 0
		histories.value = CollectedDataLifecycleSnapshot(1, 999)
		window.withCurrentPages(old) { actions++ }
		runCurrent()
		window.current.pages shouldBe null
		dailySummariesFlow.subscriptionCount.value shouldBe 0
		stepsNumericSummaryRepository.cancelledRequests.size shouldBe 1
		settlement.subscriptionCount.value shouldBe 1
		room = ChartHistory(1, 999, 2)
		stepsNumericSummaryRepository.result = StepsNumericSummary.Materializing
		settlement.value = room
		runCurrent()
		val fresh = requireNotNull(window.current.pages)
		assertTrue(old !== fresh)
		window.withCurrentPages(old) { actions++ }
		window.withCurrentPages(fresh) { actions++ }
		runCurrent()
		actions shouldBe 1
		settlement.subscriptionCount.value shouldBe 0
		verify(exactly = 2) { dailySummaryRepository.observeChartWindow(any(), any(), any()) }
		owner.close()
	}

	@Test
	fun `terminal Steps storage empty short and wrong lifecycle recover without a new chart or pager`() = runManagedTest {
		val today = LocalDate.now().toEpochDay()
		val days = (today - 6L..today).map { StepsDailyDisplayDay(it, StepsDailyDisplayValue.Complete(5L)) }
		val good = StepsDailyDisplay.Snapshot(0L, days, room)
		var calls = 0
		stepsNumericSummaryRepository.overrideDisplay = {
			when (++calls) {
				1 -> flowOf(StepsDailyDisplay.StorageUnavailable)
				2 -> kotlinx.coroutines.flow.emptyFlow()
				3 -> flowOf(good.copy(days = days.takeLast(1)))
				4 -> flowOf(good.copy(history = room.copy(epoch = 3)))
				5 -> flowOf(good.copy(history = room.copy(retainedFromMs = 10)))
				else -> MutableStateFlow(good)
			}
		}
		val window = createViewModel().windows
		val owner = window.open()
		runCurrent()
		val pages = requireNotNull(window.current.pages)
		repeat(5) {
			window.current.retrySteps shouldBe true
			window.current.steps shouldBe StepsDailyDisplay.StorageUnavailable
			window.current.status shouldBe StructuralStatus.Ready
			window.retrySteps()
			runCurrent()
		}
		window.current.steps shouldBe good
		window.current.retrySteps shouldBe false
		window.current.pages shouldBe pages
		verify(exactly = 1) { dailySummaryRepository.observeChartWindow(any(), any(), any()) }
		owner.close()
	}

	@Test
	fun `replacement never takes Steps A from the previous owner even if its chart is B or absent`() = runManagedTest {
		for (hasChart in listOf(true, false)) {
			val today = LocalDate.now().toEpochDay()
			val days = (today - 6L..today).map { StepsDailyDisplayDay(it, StepsDailyDisplayValue.Complete(99)) }
			room = ChartHistory(0, null, 1)
			val previous = StepsDailyDisplay.Snapshot(1L, days, room)
			val fresh = CompletableDeferred<StepsDailyDisplay>()
			var count = 0
			stepsNumericSummaryRepository.overrideDisplay = {
				if (++count == 1) { MutableStateFlow(previous) } else { flow { emit(fresh.await()) } }
			}
			val chart = MutableStateFlow(DailyChartWindow(room, emptyList(), true))
			every { dailySummaryRepository.observeChartWindow(any(), any(), any()) } returns
				if (hasChart) { chart } else { flow { kotlinx.coroutines.awaitCancellation() } }
			val window = createViewModel().windows
			val old = window.open()
			runCurrent()
			room = room.copy(revision = 2L)
			chart.value = chart.value.copy(history = room)
			runCurrent()
			val stale = window.current
			stale.steps shouldBe previous
			val next = window.open()
			val retired = mutableListOf<StatsFrame>()
			val collector = backgroundScope.launch { old.values.collect { retired += it } }
			old.close()
			runCurrent()
			next.qualify(stale) shouldBe StatsFrame()
			window.current.steps shouldBe StepsDailyDisplay.Materializing
			(window.current.status == StructuralStatus.Ready) shouldBe hasChart
			val expected = previous.copy(sourceEvidenceRevision = 2L, history = room,
				days = days.map { it.copy(value = StepsDailyDisplayValue.Complete(3L)) })
			fresh.complete(expected)
			runCurrent()
			window.current.steps shouldBe expected
			retired.distinct() shouldBe listOf(StatsFrame())
			collector.cancel()
			next.close()
			runCurrent()
		}
	}

	@Test
	fun `terminal valid chart and stalled Steps restart independently and keep the healthy sibling`() = runManagedTest {
		val today = LocalDate.now().toEpochDay()
		val valid = DailyChartWindow(room, listOf(DailySummary(today, DistanceM(5f), DurationMs(10), 1, DurationMs(1))), true)
		var charts = 0
		every { dailySummaryRepository.observeChartWindow(any(), any(), any()) } answers {
			if (++charts == 1) { flowOf(valid) } else { MutableStateFlow(valid) }
		}
		val days = (today - 6L..today).map { StepsDailyDisplayDay(it, StepsDailyDisplayValue.Complete(3L)) }
		val complete = StepsDailyDisplay.Snapshot(0L, days, room)
		var attempts = 0
		stepsNumericSummaryRepository.overrideDisplay = {
			when (++attempts) {
				1 -> MutableStateFlow(StepsDailyDisplay.Materializing)
				2 -> MutableStateFlow(complete.copy(days = days.dropLast(1) +
					StepsDailyDisplayDay(today, StepsDailyDisplayValue.Materializing)))
				else -> MutableStateFlow(complete)
			}
		}
		val window = createViewModel().windows
		val owner = window.open()
		runCurrent()
		val pages = requireNotNull(window.current.pages)
		repeat(2) {
			window.current.chartEnded shouldBe true
			window.current.charts?.weeklyBars?.last()?.distanceM shouldBe 5f
			window.current.retrySteps shouldBe true
			window.retrySteps()
			runCurrent()
		}
		charts shouldBe 1
		window.current.steps shouldBe complete
		window.retryCharts()
		runCurrent()
		window.current.chartEnded shouldBe false
		window.current.steps shouldBe complete
		window.current.pages shouldBe pages
		attempts shouldBe 3
		charts shouldBe 2
		owner.close()
	}

	@Test
	fun `erase invalidates a suspended read and the previously rendered chart and Steps together`() = runManagedTest {
		val day = LocalDate.now().toEpochDay()
		dailySummariesFlow.value = listOf(DailySummary(day, DistanceM(91f), DurationMs(10), 1, DurationMs(5)))
		var cancelled = false
		every { dailySummaryRepository.observeChartWindow(any(), any(), any()) } returns flow {
			val initial = room
			if (initial.epoch == 0L) {
				emit(DailyChartWindow(initial, dailySummariesFlow.value, true))
				try {
					kotlinx.coroutines.awaitCancellation()
				} finally {
					cancelled = true
				}
			} else { emit(DailyChartWindow(initial, emptyList(), true)) }
		}
		val window = createViewModel().windows
		val owner = window.open()
		backgroundScope.launch { owner.collectUntilCancelled() }
		runCurrent()
		val stale = window.current
		owner.qualify(stale) shouldBe stale
		room = ChartHistory(1, null, 2)
		stepsNumericSummaryRepository.result = StepsNumericSummary.Materializing
		histories.value = CollectedDataLifecycleSnapshot(1, null)
		runCurrent()
		cancelled shouldBe true
		owner.qualify(stale) shouldBe StatsFrame()
		window.current.charts?.heatmapData?.isEmpty() shouldBe true
		window.current.steps shouldBe StepsDailyDisplay.Materializing
		owner.close()
	}

	@Test
	fun `both DST transitions use local midnight once and keep one chart reader`() = runManagedTest {
		val original = TimeZone.getDefault()
		val zone = ZoneId.of("Europe/Prague")
		try {
			TimeZone.setDefault(TimeZone.getTimeZone(zone))
			for ((day, hours) in listOf(LocalDate.of(2026, 3, 29) to 23, LocalDate.of(2026, 10, 25) to 25)) {
				val clock = FixedClock(day.atStartOfDay(zone).toInstant().toEpochMilli())
				val window = createViewModel(clock = clock).windows
				val owner = window.open()
				backgroundScope.launch { owner.collectUntilCancelled() }
				runCurrent()
				val elapsed = hours * 3_600_000L
				clock.advance(elapsed - 1L)
				advanceTimeBy(elapsed - 1L)
				runCurrent()
				window.current.charts?.weeklyBars?.last()?.epochDay shouldBe day.toEpochDay()
				clock.advance(1)
				advanceTimeBy(1)
				runCurrent()
				window.current.charts?.weeklyBars?.last()?.epochDay shouldBe day.plusDays(1).toEpochDay()
				dailySummariesFlow.subscriptionCount.value shouldBe 1
				owner.close()
				runCurrent()
			}
		} finally {
			TimeZone.setDefault(original)
		}
	}
}

@OptIn(ExperimentalCoroutinesApi::class)
internal open class SessionStatsFixture {
	protected val testDispatcher = StandardTestDispatcher()
	private val viewModelStore = ViewModelStore()
	private var nextViewModelId = 0
	protected val sessionStatsUiFormatter: SessionStatsUiFormatter = mockk()
	protected val dailySummaryRepository: DailySummaryRepository = mockk()
	protected val stepsNumericSummaryRepository = FakeStepsNumericSummaryRepository()
	private val tripPresentationRepository: TripPresentationRepository = mockk()
	private val wifiObservationRepository: WifiObservationRepository = mockk()
	private val gpxShareHelper: GpxShareHelper = mockk(relaxed = true)
	private val lifecycle: CollectedDataLifecycleStore = mockk()
	protected val histories = MutableStateFlow(CollectedDataLifecycleSnapshot(0L, null))
	protected var room = ChartHistory(0L, null, 0L)
	protected val dailySummariesFlow = MutableStateFlow<List<DailySummary>>(emptyList())

	@BeforeEach
	fun setUp() {
		Dispatchers.setMain(testDispatcher)
		every { lifecycle.snapshots } returns histories
		coEvery { lifecycle.snapshot() } coAnswers { histories.value }
		coEvery { dailySummaryRepository.awaitHistory(any(), any()) } coAnswers { room }
		every { dailySummaryRepository.observeChartWindow(any(), any(), any()) } returns
			dailySummariesFlow.map { DailyChartWindow(room, it, true) }
		coEvery {
			wifiObservationRepository.getStatsSummary()
		} returns WifiObservationStatsSummary(
			uniqueNetworks = 0L,
			totalScans = 0L,
			averageNetworksPerScan = 0.0,
		).right()
		every { tripPresentationRepository.getPagedTrips() } returns mockk<PagingSource<Int, Trip>>()
		every {
			tripPresentationRepository.getPagedTripsOverlapping(any(), any())
		} returns mockk<PagingSource<Int, Trip>>()
	}

	@AfterEach
	fun tearDown() {
		Dispatchers.resetMain()
	}

	protected suspend fun StatsWindow.Subscription.collectUntilCancelled() {
		try {
			values.collect()
		} finally {
			close()
		}
	}

	protected fun TestScope.subscribeCharts(vm: StatsPresenterViewModel) =
		backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { vm.windows.open().collectUntilCancelled() }

	protected fun runManagedTest(testBody: suspend TestScope.() -> Unit) = runTest {
		try {
			testBody()
		} finally {
			viewModelStore.clear()
		}
	}

	protected fun createViewModel(
		sessionStatsRepository: SessionStatsRepository = FakeSessionStatsRepository(
			allTimeResult = sampleSnapshot().right(),
			betweenResult = sampleSnapshot().right(),
		),
		savedStateHandle: SavedStateHandle = SavedStateHandle(),
		clock: Clock = FixedClock(System.currentTimeMillis()),
		dispatchers: DispatchersProvider = DefaultDispatchersProvider,
	): StatsPresenterViewModel {
		return StatsPresenterViewModel(
			tripPresentationRepository = tripPresentationRepository,
			sessionStatsRepository = sessionStatsRepository,
			dailySummaryRepository = dailySummaryRepository,
			stepsNumericSummaryRepository = stepsNumericSummaryRepository,
			wifiObservationRepository = wifiObservationRepository,
			cellSignalRepository = io.mockk.mockk(relaxed = true),
			gpxShareHelper = gpxShareHelper,
			sessionStatsUiFormatter = sessionStatsUiFormatter,
			savedStateHandle = savedStateHandle,
			clock = clock,
			dispatchers = dispatchers,
			lifecycle = lifecycle,
		).also { viewModelStore.put("stats-${nextViewModelId++}", it) }
	}

	protected fun sampleSnapshot(): SessionStatsSnapshot {
		return SessionStatsSnapshot(
			duration = DurationMs(12_000L),
			collections = 42L,
			totalDistance = DistanceM(1234.5f),
			onFootDistance = DistanceM(456.7f),
			inVehicleDistance = DistanceM(890.1f),
			tripCount = 9L,
			locationCount = 77L,
			wifiCount = 4L,
			cellCount = 5L,
		)
	}

	protected class FakeSessionStatsRepository(
		private val allTimeResult: arrow.core.Either<StatsError, SessionStatsSnapshot>,
		private val betweenResult: arrow.core.Either<StatsError, SessionStatsSnapshot>,
	) : SessionStatsRepository {
		var allTimeCalls: Int = 0
		var betweenCalls: Int = 0
		var capturedFrom: EpochMs? = null
		var capturedTo: EpochMs? = null

		override suspend fun getAllTime(): arrow.core.Either<StatsError, SessionStatsSnapshot> {
			allTimeCalls += 1
			return allTimeResult
		}

		override suspend fun getBetween(
			fromMs: EpochMs,
			toMs: EpochMs,
		): arrow.core.Either<StatsError, SessionStatsSnapshot> {
			betweenCalls += 1
			capturedFrom = fromMs
			capturedTo = toMs
			return betweenResult
		}
	}

	protected class FakeStepsNumericSummaryRepository : StepsNumericSummaryRepository {
		override suspend fun readDisplay(request: StepsNumericSummaryRequest): StepsDailyDisplay = read(request).displayFor(request)

		var displayResult: StepsDailyDisplay? = null
		var overrideDisplay: (() -> Flow<StepsDailyDisplay>)? = null
		val displayRequests = mutableListOf<StepsNumericSummaryRequest>()
		override fun observeDisplay(request: StepsNumericSummaryRequest): Flow<StepsDailyDisplay> {
			displayRequests += request
			return overrideDisplay?.invoke() ?: observe(request).map { displayResult ?: it.displayFor(request) }
		}

		private val summaries = MutableStateFlow<StepsNumericSummary>(
			StepsNumericSummary.Unverifiable(StepsNumericUnverifiableReason.NOT_CAPTURED),
		)
		var result: StepsNumericSummary
			get() = summaries.value
			set(value) {
				summaries.value = value
			}
		val requests = mutableListOf<StepsNumericSummaryRequest>()
		val readRequests = mutableListOf<StepsNumericSummaryRequest>()
		val cancelledRequests = mutableListOf<StepsNumericSummaryRequest>()

		override suspend fun read(request: StepsNumericSummaryRequest): StepsNumericSummary {
			readRequests += request
			return result
		}

		override suspend fun readBatch(
			requests: List<StepsNumericSummaryRequest>,
		): StepsNumericSummaryBatch = StepsNumericSummaryBatch(
			summaries = requests.map { request -> read(request) },
		)

		override fun observe(request: StepsNumericSummaryRequest): Flow<StepsNumericSummary> = flow {
			requests += request
			try {
				emitAll(summaries)
			} finally {
				cancelledRequests += request
			}
		}

		override fun observeBatch(
			requests: List<StepsNumericSummaryRequest>,
		): Flow<StepsNumericSummaryBatch> = flow {
			emit(readBatch(requests))
		}
	}
}

private fun StepsNumericSummary.displayFor(request: StepsNumericSummaryRequest): StepsDailyDisplay = when (this) {
	is StepsNumericSummary.Ready -> StepsDailyDisplay.Snapshot(1L, history = ChartHistory(0, null, 1),
		days = days.map { StepsDailyDisplayDay(it.epochDay, StepsDailyDisplayValue.Complete(it.steps)) })
	StepsNumericSummary.Materializing -> StepsDailyDisplay.Materializing
	is StepsNumericSummary.Unverifiable -> StepsDailyDisplay.Snapshot(1L, history = ChartHistory(0, null, 1),
		days = (request.firstEpochDay..request.lastEpochDayInclusive).map {
			StepsDailyDisplayDay(it, StepsDailyDisplayValue.Unavailable(reason))
		})
}
