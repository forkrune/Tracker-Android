package com.adsamcik.tracker.tracker.di

import com.adsamcik.tracker.shared.base.Time
import com.adsamcik.tracker.shared.base.database.dao.LiveStatsDao
import com.adsamcik.tracker.shared.base.database.dao.TripDao
import com.adsamcik.tracker.shared.base.di.DailySummary
import com.adsamcik.tracker.shared.base.di.DailySummaryProvider
import com.adsamcik.tracker.stats.api.repository.DailySummaryRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** On-demand saved-day measurements and a separate stream for the active tracking summary. */
class DefaultDailySummaryProvider(
	private val tripDao: TripDao,
	private val dailySummaries: DailySummaryRepository,
	private val liveStatsDao: LiveStatsDao,
	private val ioDispatcher: CoroutineDispatcher
) : DailySummaryProvider {

	override suspend fun fetchTodaySummary(): DailySummary? = withContext(ioDispatcher) {
		val now = Time.now
		val today = now.toLocalDate()
		val day = today.toEpochDay()
		val savedDay = dailySummaries.getBetween(day, day)
		val saved = savedDay.getOrNull()?.singleOrNull()
		// A recently ended trip can already exist while its duration/count are being materialized.
		val trips = if (saved == null || (saved.tripCount == 0 && saved.totalDuration.raw == 0L)) {
			val startOfDay = today.atStartOfDay(now.zone).toInstant().toEpochMilli()
			tripDao.getTodaySummary(startOfDay, now.toInstant().toEpochMilli())
		} else {
			null
		}
		val duration = trips?.totalDurationMs ?: saved?.totalDuration?.raw ?: 0L
		val sessionCount = trips?.tripCount ?: saved?.tripCount ?: 0
		val measuredDistance = saved?.takeIf { it.hasMeasuredDistance }?.totalDistance?.raw
		savedSummary(measuredDistance, duration, sessionCount, savedDay.isLeft() || saved?.distanceIsPartial == true)
	}

	private fun savedSummary(
		measuredDistance: Float?,
		duration: Long,
		sessionCount: Int,
		partial: Boolean,
	): DailySummary? {
		if (measuredDistance == null && !hasNonStepSummaryEvidence(0f, duration, sessionCount)) {
			return null
		}
		return DailySummary(
			totalDistanceM = measuredDistance ?: 0f,
			totalDurationMs = duration,
			sessionCount = sessionCount,
			hasMeasuredDistance = measuredDistance != null,
			distanceIsPartial = partial,
		)
	}

	override fun observeTodayLive(): Flow<DailySummary?> {
		return liveStatsDao.getFlow().map { liveStats ->
			val epochDay = Time.now.toLocalDate().toEpochDay()
			if (
				liveStats != null &&
				liveStats.dateEpochDay == epochDay &&
				hasNonStepSummaryEvidence(
					distanceM = liveStats.dayTotalDistanceM,
					durationMs = liveStats.dayTotalDurationMs,
					sessionCount = 0,
				)
			) {
				DailySummary(
					totalDistanceM = liveStats.dayTotalDistanceM,
					totalDurationMs = liveStats.dayTotalDurationMs,
					sessionCount = 1
				)
			} else {
				null
			}
		}
	}
}

/** Raw aggregate Steps are not evidence that a product-visible session or day exists. */
internal fun hasNonStepSummaryEvidence(
	distanceM: Float,
	durationMs: Long,
	sessionCount: Int,
): Boolean = distanceM > 0f || durationMs > 0L || sessionCount > 0
