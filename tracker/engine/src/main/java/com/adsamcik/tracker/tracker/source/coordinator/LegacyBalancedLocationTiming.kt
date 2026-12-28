package com.adsamcik.tracker.tracker.source.coordinator

import com.adsamcik.tracker.shared.preferences.tracking.SourceQos
import com.adsamcik.tracker.tracker.source.model.DirectSourceDemandPurpose
import com.adsamcik.tracker.tracker.source.model.LocationPlan
import com.adsamcik.tracker.tracker.source.model.SourceDemandContractFactory
import com.adsamcik.tracker.tracker.source.model.SourceKind

/** Legacy Balanced capture separates the user's sampling interval from optional provider batching. */
internal object LegacyBalancedLocationTiming {
	private const val MINIMUM_BATCH_MS = 10_000L
	private const val FIVE_INTERVALS_MS_PER_SECOND = 5_000L

	private val deadlineMs = SourceDemandContractFactory.forQos(
		SourceKind.LOCATION,
		SourceQos.BALANCED.stableCode,
		DirectSourceDemandPurpose.SESSION_CAPTURE,
	).let { contract ->
		minOf(contract.maximumProviderItemAgeMs, contract.requestedDeliveryLatencyMs ?: Long.MAX_VALUE)
	}

	/** Keep the historical batch window wherever feasible. Only unused delivery slack may be batched. */
	fun batchDelayMs(seconds: Int): Long =
		minOf(deadlineMs, maxOf(MINIMUM_BATCH_MS, seconds * FIVE_INTERVALS_MS_PER_SECOND))

	/** Never shorten an impossible sampling interval to make it appear feasible. */
	fun withinDeadline(plan: LocationPlan): Boolean =
		plan.requestedIntervalMs in 1L..deadlineMs &&
			plan.minimumUpdateIntervalMs in 1L..plan.requestedIntervalMs &&
			plan.maximumBatchDelayMs in 0L..deadlineMs
}
