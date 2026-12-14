package com.adsamcik.tracker.tracker.source.control

import com.adsamcik.tracker.tracker.source.model.LocationFixPayload
import com.adsamcik.tracker.tracker.source.model.SourceEvidenceCandidate
import com.adsamcik.tracker.tracker.source.model.SourceQualityFlag
import kotlin.math.abs

/** Sustained precise, predictable fixes permit a longer callback batch delay. */
internal class SlowLocationBatching {
	private var first: Sample? = null
	private var last: Sample? = null

	fun observe(candidate: SourceEvidenceCandidate<*>, location: LocationFixPayload, nowNanos: Long) {
		val at = candidate.observedElapsedRealtimeNanos
		val age = nowNanos - at
		val fresh = age <= MAX_FRESH_DELIVERY_AGE_NANOS
		// Recent batched turns can end the longer delay. Only fresh fixes can earn or extend it.
		if (!fresh && !canCheckBatchedFix(candidate, age)) {
			return
		}
		val next = sample(candidate, location, at)
		val anchor = first
		val previous = last
		if (next != null && anchor != null && previous != null && next.continues(anchor, previous)) {
			if (fresh) {
				last = next
			}
			return
		}
		invalidate(at)
		if (fresh && next != null) {
			first = next
			last = next
		}
	}

	fun invalidate(atNanos: Long) {
		if (last?.let { it.atNanos > atNanos } == true) {
			return
		}
		first = null
		last = null
	}

	fun expiresAt(nowNanos: Long): Long? {
		val previous = last ?: return null
		val deadline = previous.atNanos + MAX_FIX_GAP_NANOS
		if (nowNanos >= deadline) {
			invalidate(nowNanos)
			return null
		}
		return deadline.takeIf { confirmed() }
	}

	private fun confirmed(): Boolean {
		val start = first ?: return false
		val end = last ?: return false
		return end.atNanos - start.atNanos >= MIN_STABLE_SPAN_NANOS
	}

	private fun canCheckBatchedFix(candidate: SourceEvidenceCandidate<*>, age: Long): Boolean =
		age < MAX_FIX_GAP_NANOS && last != null && SourceQualityFlag.BATCHED in candidate.quality.flags

	private fun sample(candidate: SourceEvidenceCandidate<*>, location: LocationFixPayload, at: Long): Sample? {
		if (location.isMock == true || candidate.quality.flags.any { it != SourceQualityFlag.BATCHED }) {
			return null
		}
		val accuracy = location.horizontalAccuracyMeters?.takeIf { it in 0f..MAX_HORIZONTAL_ACCURACY_METERS }
			?: return null
		val speed = preciseSlowSpeed(location.speedMetersPerSecond, candidate.locationSpeedAccuracyMetersPerSecond)
		val bearing = preciseBearing(location.bearingDegrees, candidate.locationBearingAccuracyDegrees)
		return if (speed != null && bearing != null) {
			Sample(location, at, accuracy, speed, bearing)
		} else {
			null
		}
	}

	private fun preciseSlowSpeed(speed: Float?, accuracy: Float?): Float? {
		if (accuracy == null || accuracy !in 0f..MAX_SPEED_ACCURACY_METERS_PER_SECOND) {
			return null
		}
		return speed?.takeIf {
			it in (MIN_SLOW_SPEED_METERS_PER_SECOND + accuracy)..(MAX_SLOW_SPEED_METERS_PER_SECOND - accuracy)
		}
	}

	private fun preciseBearing(bearing: Float?, accuracy: Float?): Float? =
		if (bearing != null && accuracy != null && bearing in 0f..FULL_CIRCLE_DEGREES &&
			accuracy in 0f..MAX_BEARING_ACCURACY_DEGREES
		) {
			bearing
		} else {
			null
		}

	private data class Sample(
		val location: LocationFixPayload,
		val atNanos: Long,
		val horizontalAccuracy: Float,
		val speed: Float,
		val bearing: Float,
	) {
		fun continues(anchor: Sample, previous: Sample): Boolean {
			val elapsedNanos = atNanos - previous.atNanos
			val headingDifference = abs(bearing - anchor.bearing)
			if (elapsedNanos !in 1..<MAX_FIX_GAP_NANOS ||
				minOf(headingDifference, FULL_CIRCLE_DEGREES - headingDifference) > MAX_BEARING_CHANGE_DEGREES ||
				abs(speed - anchor.speed) > MAX_SPEED_CHANGE_METERS_PER_SECOND
			) {
				return false
			}
			val distance = haversineMeters(
				previous.location.latitudeDegrees, previous.location.longitudeDegrees,
				location.latitudeDegrees, location.longitudeDegrees,
			)
			val maximumDistance = MAX_SLOW_SPEED_METERS_PER_SECOND * (elapsedNanos.toDouble() / NANOS_PER_SECOND) +
				previous.horizontalAccuracy + horizontalAccuracy
			return distance <= maximumDistance
		}
	}

	private companion object {
		const val NANOS_PER_SECOND = 1_000_000_000L
		const val MIN_STABLE_SPAN_NANOS = 90 * NANOS_PER_SECOND
		const val MAX_FRESH_DELIVERY_AGE_NANOS = 3 * NANOS_PER_SECOND
		// The 15-second Fused batch window has five seconds of headroom before fallback.
		const val MAX_FIX_GAP_NANOS = 20 * NANOS_PER_SECOND
		const val MAX_HORIZONTAL_ACCURACY_METERS = 12f
		const val MIN_SLOW_SPEED_METERS_PER_SECOND = 0.35f
		const val MAX_SLOW_SPEED_METERS_PER_SECOND = 1.65f
		const val MAX_SPEED_ACCURACY_METERS_PER_SECOND = 0.35f
		const val MAX_SPEED_CHANGE_METERS_PER_SECOND = 0.45f
		const val MAX_BEARING_ACCURACY_DEGREES = 20f
		const val MAX_BEARING_CHANGE_DEGREES = 25f
		const val FULL_CIRCLE_DEGREES = 360f
	}
}
