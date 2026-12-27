package com.adsamcik.tracker.stats.api.repository

import arrow.core.Either
import com.adsamcik.tracker.stats.api.error.StatsError
import com.adsamcik.tracker.stats.api.value.DistanceM
import com.adsamcik.tracker.stats.api.value.DurationMs
import kotlinx.coroutines.flow.Flow

/** Independent day metrics. Steps require [StepsNumericSummaryRepository] source qualification. */
data class DailySummary(
	val dayEpoch: Long,
	val totalDistance: DistanceM,
	val totalDuration: DurationMs,
	val tripCount: Int,
	val activeTrackingDuration: DurationMs,
	val hasMeasuredDistance: Boolean = true,
	val distanceIsPartial: Boolean = false,
)

/** Room authority for a chart read or a newly visible Statistics owner. */
data class ChartHistory(val epoch: Long, val retainedFromMs: Long?, val revision: Long)

/** Partial rows remain useful, but cannot establish an empty history. */
data class DailyChartWindow(
	val history: ChartHistory,
	val days: List<DailySummary>,
	val available: Boolean,
	val incompleteDays: Set<Long> = emptySet(),
)

interface DailySummaryRepository {
	/** Wait for Room to mirror the durable boundary without opening a measurement scan. */
	suspend fun awaitHistory(epoch: Long, retainedFromMs: Long?): ChartHistory
	/** Observe the inclusive day range with its saved evidence and any incomplete days. */
	fun observeChartWindow(fromDay: Long, toDay: Long, zoneId: String): Flow<DailyChartWindow>
	fun observeToday(): Flow<DailySummary?>
	fun observeWeek(): Flow<List<DailySummary>>
	suspend fun getBetween(fromDay: Long, toDay: Long): Either<StatsError, List<DailySummary>>
	fun observeBetween(fromDay: Long, toDay: Long): Flow<List<DailySummary>>
}
