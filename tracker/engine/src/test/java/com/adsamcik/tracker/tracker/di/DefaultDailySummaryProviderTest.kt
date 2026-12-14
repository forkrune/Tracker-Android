package com.adsamcik.tracker.tracker.di

import arrow.core.right
import com.adsamcik.tracker.shared.base.Time
import com.adsamcik.tracker.shared.base.database.dao.LiveStatsDao
import com.adsamcik.tracker.shared.base.database.dao.TripDao
import com.adsamcik.tracker.shared.base.database.data.LiveStatsEntity
import com.adsamcik.tracker.shared.base.database.data.TripDaySummary
import com.adsamcik.tracker.stats.api.repository.DailySummary
import com.adsamcik.tracker.stats.api.repository.DailySummaryRepository
import com.adsamcik.tracker.stats.api.value.DistanceM
import com.adsamcik.tracker.stats.api.value.DurationMs
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.time.LocalDate
import java.util.TimeZone
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class DefaultDailySummaryProviderTest {

	private val tripDao = mockk<TripDao>()
	private val dailySummaries = mockk<DailySummaryRepository>()
	private val liveStatsDao = mockk<LiveStatsDao>()

	@Test
	fun `raw Steps-only materialized rows do not fabricate product presence`() = runTest {
		coEvery { dailySummaries.getBetween(any(), any()) } returns listOf(savedDay()).right()
		coEvery { tripDao.getTodaySummary(any(), any()) } returns TripDaySummary(0, 0f, 4_000, 0L)
		val provider = provider(StandardTestDispatcher(testScheduler))

		provider.fetchTodaySummary() shouldBe null

		coVerify(exactly = 1) { tripDao.getTodaySummary(any(), any()) }
	}

	@Test
	fun `daily duration remains visible without inventing a session count`() = runTest {
		coEvery { dailySummaries.getBetween(any(), any()) } returns listOf(savedDay(durationMs = 60_000L)).right()
		val provider = provider(StandardTestDispatcher(testScheduler))

		val summary = provider.fetchTodaySummary()

		summary?.totalDurationMs shouldBe 60_000L
		summary?.sessionCount shouldBe 0
		coVerify(exactly = 0) { tripDao.getTodaySummary(any(), any()) }
	}

	@Test
	fun `saved Today reads measured distance even when the live row has an older total`() = runTest {
		val day = LocalDate.now().toEpochDay()
		coEvery { liveStatsDao.get() } returns liveStats(todayEpochDay(), steps = 0, distanceM = 57.23f)
		coEvery { dailySummaries.getBetween(day, day) } returns listOf(
			savedDay(distanceM = 67.25f, durationMs = 60_000L, tripCount = 1, partial = true),
		).right()
		val provider = provider(StandardTestDispatcher(testScheduler))

		val summary = provider.fetchTodaySummary()
		summary?.totalDistanceM shouldBe 67.25f
		summary?.hasMeasuredDistance shouldBe true
		summary?.distanceIsPartial shouldBe true
		summary?.sessionCount shouldBe 1
		coVerify(exactly = 0) { liveStatsDao.get() }
		coVerify(exactly = 0) { tripDao.getTodaySummary(any(), any()) }
	}

	@Test
	fun `recently ended trip supplies duration and count while missing distance stays unknown`() = runTest {
		coEvery { dailySummaries.getBetween(any(), any()) } returns listOf(savedDay(partial = true)).right()
		coEvery { tripDao.getTodaySummary(any(), any()) } returns TripDaySummary(1, 57.23f, 4_000, 60_000L)
		val provider = provider(StandardTestDispatcher(testScheduler))

		val summary = provider.fetchTodaySummary()
		summary?.hasMeasuredDistance shouldBe false
		summary?.distanceIsPartial shouldBe true
		summary?.totalDistanceM shouldBe 0f
		summary?.sessionCount shouldBe 1
		summary?.totalDurationMs shouldBe 60_000L
	}

	@Test
	fun `stationary ambient fixes provide a known zero without a trip`() = runTest {
		coEvery { dailySummaries.getBetween(any(), any()) } returns listOf(savedDay(distanceM = 0f)).right()
		coEvery { tripDao.getTodaySummary(any(), any()) } returns null
		val provider = provider(StandardTestDispatcher(testScheduler))

		val summary = provider.fetchTodaySummary()
		summary?.totalDistanceM shouldBe 0f
		summary?.hasMeasuredDistance shouldBe true
		summary?.sessionCount shouldBe 0
	}

	@Test
	fun `live duration remains visible while raw Steps-only live state is omitted`() = runTest {
		val epochDay = todayEpochDay()
		val provider = provider(StandardTestDispatcher(testScheduler))
		every { liveStatsDao.getFlow() } returns flowOf(liveStats(epochDay, steps = 4_000))

		provider.observeTodayLive().first() shouldBe null

		every { liveStatsDao.getFlow() } returns flowOf(
			liveStats(epochDay, steps = 4_000, durationMs = 60_000L),
		)
		val summary = provider.observeTodayLive().first()
		summary?.totalDurationMs shouldBe 60_000L
		summary?.sessionCount shouldBe 1
	}

	@Test
	fun `live Today selects the current local day in Prague`() = runTest {
		val originalZone = TimeZone.getDefault()
		try {
			TimeZone.setDefault(TimeZone.getTimeZone("Europe/Prague"))
			val day = todayEpochDay()
			every { liveStatsDao.getFlow() } returns flowOf(
				liveStats(day - 1L, steps = 0, distanceM = 57.23f),
				liveStats(day, steps = 0, distanceM = 67.25f),
			)
			val values = provider(StandardTestDispatcher(testScheduler)).observeTodayLive().toList()

			values.map { it?.totalDistanceM } shouldBe listOf(null, 67.25f)
		} finally {
			TimeZone.setDefault(originalZone)
		}
	}

	@Test
	fun `non-Step evidence recognizes each independent product fact`() {
		hasNonStepSummaryEvidence(distanceM = 1f, durationMs = 0L, sessionCount = 0) shouldBe true
		hasNonStepSummaryEvidence(distanceM = 0f, durationMs = 1L, sessionCount = 0) shouldBe true
		hasNonStepSummaryEvidence(distanceM = 0f, durationMs = 0L, sessionCount = 1) shouldBe true
		hasNonStepSummaryEvidence(distanceM = 0f, durationMs = 0L, sessionCount = 0) shouldBe false
	}

	private fun provider(dispatcher: CoroutineDispatcher) = DefaultDailySummaryProvider(
		tripDao = tripDao,
		dailySummaries = dailySummaries,
		liveStatsDao = liveStatsDao,
		ioDispatcher = dispatcher,
	)

	private fun todayEpochDay(): Long = LocalDate.now().toEpochDay()

	private fun liveStats(
		epochDay: Long,
		steps: Int,
		distanceM: Float = 0f,
		durationMs: Long = 0L,
	) = LiveStatsEntity(
		dateEpochDay = epochDay,
		sessionDistanceM = distanceM,
		sessionSteps = steps,
		sessionDurationMs = durationMs,
		dayTotalDistanceM = distanceM,
		dayTotalSteps = steps,
		dayTotalDurationMs = durationMs,
		lastUpdatedMs = Time.nowMillis,
	)

	private fun savedDay(
		distanceM: Float? = null,
		durationMs: Long = 0L,
		tripCount: Int = 0,
		partial: Boolean = false,
	) = DailySummary(
		dayEpoch = LocalDate.now().toEpochDay(),
		totalDistance = DistanceM.coerced(distanceM ?: 0f),
		totalDuration = DurationMs(durationMs),
		tripCount = tripCount,
		activeTrackingDuration = DurationMs(durationMs),
		hasMeasuredDistance = distanceM != null,
		distanceIsPartial = partial,
	)
}
