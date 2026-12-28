package com.adsamcik.tracker.tracker.source.runtime

import com.adsamcik.tracker.tracker.source.coordinator.TrackingCoordinatorTelemetry
import com.adsamcik.tracker.tracker.source.coordinator.WakeupPlanner
import com.adsamcik.tracker.tracker.source.model.SourceKind
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CoalescingSourceWakeupSchedulerTest {
	@Test
	fun `an early coroutine return keeps the task until its elapsed deadline`() = runTest {
		val telemetry = TrackingCoordinatorTelemetry()
		val scheduler = CoalescingSourceWakeupScheduler(WakeupPlanner(), this, telemetry)
		val originalClock = CoalescingSourceWakeupScheduler.clock
		var elapsed = 0L
		val firings = mutableListOf<Long>()
		try {
			CoalescingSourceWakeupScheduler.clock = ElapsedRealtimeClock { elapsed }
			scheduler.schedule(sourceWakeupRequest("cell", SourceKind.CELL, 10L, 0L)) { firings += elapsed }
			runCurrent()
			elapsed = 5L
			advanceTimeBy(10L)
			runCurrent()
			firings.size shouldBe 0
			telemetry.snapshot().sourceTimerWakeupCount shouldBe 0L

			elapsed = 10L
			advanceTimeBy(5L)
			runCurrent()
			firings shouldBe listOf(10L)
			testScheduler.advanceUntilIdle()
			firings.size shouldBe 1
			telemetry.snapshot().sourceTimerWakeupCount shouldBe 1L
		} finally {
			CoalescingSourceWakeupScheduler.clock = originalClock
		}
	}

	@Test
	fun `absent cancellation replans an overdue sibling after sleep`() = runTest {
		val telemetry = TrackingCoordinatorTelemetry()
		val scheduler = CoalescingSourceWakeupScheduler(WakeupPlanner(), this, telemetry)
		val originalClock = CoalescingSourceWakeupScheduler.clock
		var elapsed = 0L
		var firings = 0
		try {
			CoalescingSourceWakeupScheduler.clock = ElapsedRealtimeClock { elapsed }
			scheduler.schedule(sourceWakeupRequest("wifi", SourceKind.WIFI, 10L, 0L)) { firings++ }
			runCurrent()
			elapsed = 30L
			scheduler.cancel("absent-cell")
			runCurrent()
			firings shouldBe 1
			testScheduler.currentTime shouldBe 0L
			testScheduler.advanceUntilIdle()
			firings shouldBe 1
			telemetry.snapshot().sourceTimerWakeupCount shouldBe 1L
		} finally {
			CoalescingSourceWakeupScheduler.clock = originalClock
		}
	}

	@Test
	fun `one fired timer measures every coalesced source request`() = runTest {
		val telemetry = TrackingCoordinatorTelemetry()
		val scheduler = CoalescingSourceWakeupScheduler(WakeupPlanner(), this, telemetry)
		val originalClock = CoalescingSourceWakeupScheduler.clock
		var actions = 0
		try {
			CoalescingSourceWakeupScheduler.clock = ElapsedRealtimeClock { 1_000L }
			scheduler.schedule(
				sourceWakeupRequest("wifi", SourceKind.WIFI, 1_000L, 500L),
			) { actions++ }
			scheduler.schedule(
				sourceWakeupRequest("cell", SourceKind.CELL, 1_000L, 500L),
			) { actions++ }

			runCurrent()

			actions shouldBe 2
			telemetry.snapshot().sourceTimerWakeupCount shouldBe 1L
			telemetry.snapshot().sourceTimerRequestCount shouldBe 2L
		} finally {
			CoalescingSourceWakeupScheduler.clock = originalClock
		}
	}

	@Test
	fun `last cancellation retires the driver without planning an empty queue`() = runTest {
		val telemetry = TrackingCoordinatorTelemetry()
		val scheduler = CoalescingSourceWakeupScheduler(WakeupPlanner(), this, telemetry)
		val originalClock = CoalescingSourceWakeupScheduler.clock
		var reads = 0
		val fired = mutableListOf<String>()
		try {
			CoalescingSourceWakeupScheduler.clock = ElapsedRealtimeClock {
				reads++
				testScheduler.currentTime
			}
			scheduler.schedule(sourceWakeupRequest("cell", SourceKind.CELL, 10L, 0L)) { fired += "old" }
			runCurrent()
			val before = reads
			scheduler.cancel("cell")
			scheduler.cancel("cell")
			testScheduler.advanceUntilIdle()
			reads shouldBe before
			fired.size shouldBe 0
			telemetry.snapshot().sourceTimerWakeupCount shouldBe 0L

			scheduler.schedule(sourceWakeupRequest("cell", SourceKind.CELL, 30L, 0L)) { fired += "new" }
			scheduler.cancel("wifi")
			testScheduler.advanceUntilIdle()
			fired shouldBe listOf("new")
			telemetry.snapshot().sourceTimerWakeupCount shouldBe 1L
			telemetry.snapshot().sourceTimerRequestCount shouldBe 1L
		} finally {
			CoalescingSourceWakeupScheduler.clock = originalClock
		}
	}
}
