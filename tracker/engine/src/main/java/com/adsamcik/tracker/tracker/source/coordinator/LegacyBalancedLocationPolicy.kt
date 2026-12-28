package com.adsamcik.tracker.tracker.source.coordinator

import com.adsamcik.tracker.shared.base.database.data.SourcePolicyEntity
import com.adsamcik.tracker.tracker.source.model.LocationMode
import com.adsamcik.tracker.tracker.source.model.LocationPlan

/** Recheck current capture authority independently of the planner, including on prepared starts. */
internal fun SourcePolicyEntity.allowsLegacyBalancedLocation(plan: LocationPlan): Boolean {
	val seconds = locationMinTimeSeconds?.takeIf { it > 0 } ?: return false
	val distance = locationMinDistanceMeters?.takeIf { it > 0 } ?: return false
	val validPolicy = balanceProfileVersion == null && (locationRequiredAccuracyMeters ?: 0) > 0
	val respectsBounds = plan.minimumUpdateIntervalMs >= seconds * 1_000L &&
		plan.maximumBatchDelayMs >= LegacyBalancedLocationTiming.batchDelayMs(seconds) &&
		plan.minimumDisplacementMeters >= distance.toFloat()
	return validPolicy && plan.isLegacyBalancedCapture() && respectsBounds
}

private fun LocationPlan.isLegacyBalancedCapture(): Boolean =
	(mode == LocationMode.LOW_POWER || mode == LocationMode.BALANCED) &&
		adaptiveProfileVersion == null && probeDurationMs == null &&
		minimumDisplacementMeters.isFinite() && LegacyBalancedLocationTiming.withinDeadline(this)
