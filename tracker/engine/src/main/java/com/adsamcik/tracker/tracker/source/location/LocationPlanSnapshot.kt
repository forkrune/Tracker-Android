package com.adsamcik.tracker.tracker.source.location

import com.adsamcik.tracker.shared.base.database.AppDatabase
import com.adsamcik.tracker.shared.base.database.data.LocationRegistrationPlanEntity
import com.adsamcik.tracker.shared.base.database.data.SourceDesiredPlanEntity
import com.adsamcik.tracker.shared.base.database.data.SourceEventWalEntity
import com.adsamcik.tracker.tracker.source.coordinator.EncodedSourcePlan
import com.adsamcik.tracker.tracker.source.coordinator.SourcePlanCodec
import com.adsamcik.tracker.tracker.source.model.LocationPlan
import com.adsamcik.tracker.tracker.source.model.SourceKind
import com.adsamcik.tracker.tracker.source.model.physicalConfigurationFingerprint

/** Reads historical Location plans and shares one resolved registration plan inside the Room snapshot. */
internal class LocationPlanSnapshot(
	private val database: AppDatabase,
	private val codec: SourcePlanCodec,
) {
	private var lastRegistration: Pair<RegistrationPlanKey, LocationPlan?>? = null

	suspend fun capture(wal: SourceEventWalEntity): LocationCapturePlan {
		val key = requireNotNull(wal.registrationPlanKey())
		val physicalFingerprint = requireNotNull(wal.physicalConfigurationFingerprint)
		val policyRevision = requireNotNull(wal.sourcePolicyRevision)
		val rows = database.sourcePlanStateDao().capturePlan(
			revision = key.configurationRevision,
			sourceKind = SourceKind.LOCATION.stableCode,
			registrationGeneration = key.registrationGeneration,
			authorizationRevision = key.authorizationRevision,
			includeActual = lastRegistration?.first != key,
		) ?: rejectLocation(LocationWalAdapterRejection.MISSING_HISTORICAL_PLAN)

		val desired = rows.desired
		val requestedPlan = runCatching { codec.decode(desired.payload) as? LocationPlan }.getOrNull()
		val plan = registration(wal, key) { rows.actual } ?: requestedPlan
		validateRequestedPlan(desired, requestedPlan, key.configurationRevision)
		val actualPlan = plan ?: rejectLocation(LocationWalAdapterRejection.HISTORICAL_PLAN_MISMATCH)
		if (!actualPlan.isSupportedCapturePlan(key.configurationRevision) ||
			actualPlan.physicalConfigurationFingerprint() != physicalFingerprint ||
			rows.headerPolicyRevision != policyRevision
		) {
			rejectLocation(LocationWalAdapterRejection.HISTORICAL_PLAN_MISMATCH)
		}
		return LocationCapturePlan(requireNotNull(requestedPlan), actualPlan)
	}

	suspend fun registration(wal: SourceEventWalEntity): LocationPlan? {
		val key = wal.registrationPlanKey() ?: return null
		return registration(wal, key) {
			database.locationPurposeDao().registrationPlan(
				key.registrationGeneration, key.configurationRevision, key.authorizationRevision,
			)
		}
	}

	private suspend fun registration(
		wal: SourceEventWalEntity,
		key: RegistrationPlanKey,
		stored: suspend () -> LocationRegistrationPlanEntity?,
	): LocationPlan? {
		lastRegistration?.takeIf { it.first == key }?.let { return it.second }
		return stored()?.let { validateActualPlan(wal, it, key.configurationRevision) }
			.also { lastRegistration = key to it }
	}

	private fun validateRequestedPlan(desired: SourceDesiredPlanEntity, plan: LocationPlan?, revision: Long) {
		val expectedVersion = if (plan?.adaptiveProfileVersion != null) {
			SourcePlanCodec.ADAPTIVE_LOCATION_FORMAT_VERSION
		} else {
			PLAN_PAYLOAD_VERSION
		}
		if (desired.payloadVersion != expectedVersion || desired.revision != revision ||
			desired.sourceKind != SourceKind.LOCATION.stableCode
		) {
			rejectLocation(LocationWalAdapterRejection.HISTORICAL_PLAN_MISMATCH)
		}
		val encoded = plan?.let { runCatching { codec.encode(it) }.getOrNull() }
		if (encoded == null || !encoded.bytes.contentEquals(desired.payload) || encoded.checksum != desired.payloadChecksum) {
			rejectLocation(LocationWalAdapterRejection.HISTORICAL_PLAN_MISMATCH)
		}
	}

	private fun validateActualPlan(
		wal: SourceEventWalEntity,
		stored: LocationRegistrationPlanEntity,
		revision: Long,
	): LocationPlan {
		val plan = runCatching { codec.decode(stored.payload) as? LocationPlan }.getOrNull()
		val encoded = plan?.let { runCatching { codec.encode(it) }.getOrNull() }
		if (plan == null || !stored.hasActualPlanIdentity(wal, plan) ||
			!plan.hasCanonicalRegistrationPayload(stored, encoded, revision)
		) {
			rejectLocation(LocationWalAdapterRejection.HISTORICAL_PLAN_MISMATCH)
		}
		return plan
	}
}

internal data class LocationCapturePlan(val requestedPlan: LocationPlan, val plan: LocationPlan)

private const val PLAN_PAYLOAD_VERSION = 1

private data class RegistrationPlanKey(
	val registrationGeneration: Long,
	val configurationRevision: Long,
	val authorizationRevision: Long,
)

private fun SourceEventWalEntity.registrationPlanKey(): RegistrationPlanKey? {
	val revision = configRevision ?: return null
	val authorization = authorizationRevision ?: return null
	return RegistrationPlanKey(registrationGeneration, revision, authorization)
}

private fun LocationRegistrationPlanEntity.hasActualPlanIdentity(
	wal: SourceEventWalEntity,
	plan: LocationPlan,
): Boolean = sourceInstanceId == wal.sourceInstanceId && payloadVersion == when {
	plan.passiveSystemDelivery -> SourcePlanCodec.PASSIVE_LOCATION_FORMAT_VERSION
	plan.adaptiveProfileVersion != null -> SourcePlanCodec.ADAPTIVE_LOCATION_FORMAT_VERSION
	else -> PLAN_PAYLOAD_VERSION
} && physicalConfigurationFingerprint == wal.physicalConfigurationFingerprint

private fun LocationPlan.isSupportedCapturePlan(revision: Long): Boolean =
	enabled && hasSupportedHistoricalShape() && this.revision == revision

private fun LocationPlan.hasCanonicalRegistrationPayload(
	stored: LocationRegistrationPlanEntity,
	encoded: EncodedSourcePlan?,
	expectedRevision: Long,
): Boolean = isSupportedCapturePlan(expectedRevision) && encoded != null &&
	encoded.bytes.contentEquals(stored.payload) && encoded.checksum == stored.payloadChecksum &&
	physicalConfigurationFingerprint() == stored.physicalConfigurationFingerprint
