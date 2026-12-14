package com.adsamcik.tracker.tracker.service

import com.adsamcik.tracker.shared.base.data.TrackerSession
import com.adsamcik.tracker.shared.base.database.AppDatabase
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal data class LiveStatsRecoverySeed(
	val priorDayDistanceM: Float,
	val priorDaySteps: Int,
	val priorDayDurationMs: Long,
	val priorDayTrips: Int,
	val restoredDayDistanceM: Float,
	val restoredDaySteps: Int,
	val restoredDayDurationMs: Long,
)

/** Builds the in-memory stats seed from persisted session ground truth. */
internal suspend fun AppDatabase.liveStatsRecoverySeed(
	session: TrackerSession,
	isResuming: Boolean,
	zoneId: ZoneId = ZoneId.systemDefault(),
): LiveStatsRecoverySeed {
	val day = session.dayAtEnd(zoneId)
	val priorSegments = sessionSegmentDao().getOverlapping(day.startMs, day.endMs)
		.filterNot { segment -> segment.id == session.id }
	var priorDistance = 0f
	var priorSteps = 0
	var priorDuration = 0L
	var priorTrips = 0
	priorSegments.forEach { segment ->
		val contribution = contributionForDay(
			startMs = segment.startTimeMs,
			endMs = segment.endTimeMs,
			distanceM = segment.distanceM,
			steps = segment.steps ?: 0,
			day = day,
		)
		priorDistance += contribution.distanceM
		priorSteps += contribution.steps
		priorDuration += contribution.durationMs
		if (segment.startTimeMs in day.startMs until day.endMs) priorTrips++
	}

	val restored = if (isResuming) {
		session.contributionForDay(day)
	} else {
		DayContribution()
	}
	return LiveStatsRecoverySeed(
		priorDayDistanceM = priorDistance,
		priorDaySteps = priorSteps,
		priorDayDurationMs = priorDuration,
		priorDayTrips = priorTrips,
		restoredDayDistanceM = restored.distanceM,
		restoredDaySteps = restored.steps,
		restoredDayDurationMs = restored.durationMs,
	)
}

internal data class DayContribution(
	val distanceM: Float = 0f,
	val steps: Int = 0,
	val durationMs: Long = 0L,
)

internal fun TrackerSession.contributionForEndDay(zoneId: ZoneId = ZoneId.systemDefault()): DayContribution =
	contributionForDay(dayAtEnd(zoneId))

private fun TrackerSession.contributionForDay(day: DayBounds): DayContribution = contributionForDay(
	startMs = start,
	endMs = end.coerceAtLeast(start),
	distanceM = distanceInM,
	steps = steps,
	day = day,
)

private fun contributionForDay(
	startMs: Long,
	endMs: Long,
	distanceM: Float,
	steps: Int,
	day: DayBounds,
): DayContribution {
	val durationMs = endMs - startMs
	if (durationMs <= 0L) return DayContribution()
	val inDayDuration = (minOf(endMs, day.endMs) - maxOf(startMs, day.startMs)).coerceAtLeast(0L)
	if (inDayDuration == 0L) return DayContribution()
	val fraction = inDayDuration.toDouble() / durationMs.toDouble()
	return DayContribution(
		distanceM = (distanceM * fraction).toFloat(),
		steps = (steps * fraction).toInt(),
		durationMs = inDayDuration,
	)
}

private class DayBounds(val startMs: Long, val endMs: Long)

private fun TrackerSession.dayAtEnd(zoneId: ZoneId): DayBounds {
	val epochDay = Instant.ofEpochMilli(end.coerceAtLeast(start)).atZone(zoneId).toLocalDate().toEpochDay()
	return DayBounds(startOfDayMs(epochDay, zoneId), startOfDayMs(epochDay + 1L, zoneId))
}

private fun startOfDayMs(epochDay: Long, zoneId: ZoneId): Long = LocalDate.ofEpochDay(epochDay)
	.atStartOfDay(zoneId)
	.toInstant()
	.toEpochMilli()
