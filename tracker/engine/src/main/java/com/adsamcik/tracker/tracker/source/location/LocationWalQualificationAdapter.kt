package com.adsamcik.tracker.tracker.source.location

import androidx.room.withTransaction
import com.adsamcik.tracker.shared.base.data.LocationAcquisitionMode
import com.adsamcik.tracker.shared.base.data.LocationRequestPriority
import com.adsamcik.tracker.shared.base.database.AppDatabase
import com.adsamcik.tracker.shared.base.database.dao.SourceEventWalDao
import com.adsamcik.tracker.shared.base.database.dao.SourceEventWalPayloadPreflightRow
import com.adsamcik.tracker.shared.base.database.dao.SourceEventWalDeliveryPayloadPreflightRow
import com.adsamcik.tracker.shared.base.database.data.SessionManifestIntegrity
import com.adsamcik.tracker.shared.base.database.data.SourceAuthorizationEntity
import com.adsamcik.tracker.shared.base.database.data.SourceAuthorizationSnapshot
import com.adsamcik.tracker.shared.base.database.data.SourceBrokerPurpose
import com.adsamcik.tracker.shared.base.database.data.SourceEventWalEntity
import com.adsamcik.tracker.shared.base.database.data.SourceDemandEntity
import com.adsamcik.tracker.shared.base.database.data.SourceServiceRunEntity
import com.adsamcik.tracker.shared.base.time.BootClockDomainProvider
import com.adsamcik.tracker.shared.preferences.tracking.SourceQos
import com.adsamcik.tracker.tracker.source.coordinator.SourcePlanCodec
import com.adsamcik.tracker.tracker.source.ingress.SourcePayloadCodec
import com.adsamcik.tracker.tracker.source.model.ADAPTIVE_PROVIDER_ITEM_MAXIMUM_AGE_MS
import com.adsamcik.tracker.tracker.source.model.LocationFixPayload
import com.adsamcik.tracker.tracker.source.model.LocationBackend
import com.adsamcik.tracker.tracker.source.model.LOCATION_MOCK_PROVENANCE_PAYLOAD_VERSION
import com.adsamcik.tracker.tracker.source.model.LOCATION_OPTIONAL_ACCURACY_PAYLOAD_VERSION
import com.adsamcik.tracker.tracker.source.model.LocationMode
import com.adsamcik.tracker.tracker.source.model.LocationPlan
import com.adsamcik.tracker.tracker.source.model.PlanAttribution
import com.adsamcik.tracker.tracker.source.model.SourceDeliveryIdentity
import com.adsamcik.tracker.tracker.source.model.SourceEventId
import com.adsamcik.tracker.tracker.source.model.SourceKind
import com.adsamcik.tracker.tracker.source.model.sourceDeliveryIdentity
import com.adsamcik.tracker.stats.api.PolicyTier
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import javax.inject.Inject
import kotlinx.coroutines.CancellationException

internal enum class LocationWalAdapterRejection {
	MISSING_EVENT,
	WRONG_SOURCE,
	INCOMPLETE_CAPTURE_BINDING,
	WAL_INTEGRITY_MISMATCH,
	SOURCE_SEQUENCE_MISMATCH,
	DELIVERY_IDENTITY_MISMATCH,
	DELIVERY_TOO_LARGE,
	MALFORMED_DELIVERY,
	UNSUPPORTED_PAYLOAD,
	MISSING_HISTORICAL_PLAN,
	HISTORICAL_PLAN_MISMATCH,
	MISSING_REGISTRATION,
	REGISTRATION_MISMATCH,
	MISSING_AUTHORIZATION,
	AUTHORIZATION_MISMATCH,
	MISSING_POLICY,
	POLICY_MISMATCH,
	MISSING_CONSENT,
	CONSENT_MISMATCH,
	MISSING_SESSION,
	SESSION_MISMATCH,
	AFTER_SESSION_CUTOFF,
	AFTER_AUTHORIZATION_DENIAL,
	MANIFEST_TIMELINE_UNVERIFIABLE,
	MANIFEST_MISMATCH,
	MISSING_SEGMENT,
	SEGMENT_MISMATCH,
	INVALID_STORED_ZONE,
	DELETED_EVIDENCE,
	RETAINED_EVIDENCE,
	TEMPORAL_AUTHORITY_UNVERIFIABLE,
	MOCK_PROVENANCE_UNVERIFIABLE,
}

internal sealed interface LocationWalAdapterResult {
	data class Evaluated(
		val qualification: LocationObservationQualification,
		val acquisitionMetadata: LocationWalAcquisitionMetadata =
			LocationWalAcquisitionMetadata.UNKNOWN,
	) : LocationWalAdapterResult

	data class Rejected(val reason: LocationWalAdapterRejection) : LocationWalAdapterResult
}

internal data class LocationWalAcquisitionMetadata(
	val acquisitionMode: LocationAcquisitionMode,
	val requestPriority: LocationRequestPriority,
	val requiredAccuracyMeters: Float,
	val policyTier: PolicyTier,
	val policyName: String,
	val curationVersion: Int,
	val altitudeModelVersion: Int,
	val altitudeEstimatorVersion: Int,
	val altitudeCalibrationVersion: Int,
) {
	val isQualified: Boolean
		get() = requestPriority != LocationRequestPriority.UNKNOWN &&
			requiredAccuracyMeters.isFinite() &&
			requiredAccuracyMeters >= 0f &&
			policyTier != PolicyTier.OFF &&
			policyName.isNotBlank() &&
			policyName != "UNKNOWN" &&
			curationVersion > 0 &&
			altitudeModelVersion >= 0 &&
			altitudeEstimatorVersion >= 0 &&
			altitudeCalibrationVersion >= 0

	companion object {
		val UNKNOWN = LocationWalAcquisitionMetadata(
			LocationAcquisitionMode.UNKNOWN,
			LocationRequestPriority.UNKNOWN,
			Float.NaN,
			PolicyTier.OFF,
			"UNKNOWN",
			0,
			0,
			0,
			0,
		)
	}
}

internal const val PROTECTED_LOCATION_CANONICAL_CURATION_VERSION = 1

internal fun interface ProtectedLocationWalQualifier {
	suspend fun qualify(eventId: SourceEventId): LocationWalAdapterResult
	suspend fun qualifyAmbient(eventId: SourceEventId): LocationAmbientQualification =
		LocationAmbientQualification.NotEligible
	suspend fun qualifyBatch(eventIds: List<SourceEventId>): Map<SourceEventId, LocationWalAdapterResult> =
		eventIds.distinct().associateWith { qualify(it) }
	suspend fun qualifyForPurposes(eventId: SourceEventId): LocationPurposeQualification {
		val ambient = qualifyAmbient(eventId)
		return LocationPurposeQualification(ambient, if (ambient.isAmbientOnly()) {
			null
		} else {
			qualify(eventId)
		})
	}
}

internal data class LocationPurposeQualification(
	val ambient: LocationAmbientQualification,
	val capture: LocationWalAdapterResult?,
)

private fun LocationAmbientQualification.isAmbientOnly(): Boolean = this is LocationAmbientQualification.Qualified &&
	command.wal.authorizationPurposeEligibilityMask and SourceBrokerPurpose.MASK_SESSION_CAPTURE == 0L

/**
 * Dormant read-only bridge from the canonical source WAL to the pure Location qualifier.
 *
 * The adapter accepts only an event identity. Every provider value and every authority field is
 * recovered and authenticated in one Room snapshot; no caller can supply a fix or a mutable
 * latest-plan pointer. Retained v1 rows terminate in a typed mock-provenance rejection because
 * their payload did not store that immutable provider flag. Canonical v2 rows can return a command,
 * but this adapter never persists it, so the established Location writer remains the sole writer.
 */
internal class LocationWalQualificationAdapter @Inject constructor(
	private val database: AppDatabase,
	private val payloadCodec: SourcePayloadCodec,
	private val planCodec: SourcePlanCodec,
	private val bootClockDomainProvider: BootClockDomainProvider,
) : ProtectedLocationWalQualifier {
	private val physicalReader = LocationWalPhysicalEvidenceReader()

	/** Each operation owns its snapshot; no authority survives a writer transaction. */
	override suspend fun qualify(eventId: SourceEventId): LocationWalAdapterResult = database.withTransaction {
		QualificationSnapshot().qualify(eventId)
	}

	override suspend fun qualifyBatch(eventIds: List<SourceEventId>): Map<SourceEventId, LocationWalAdapterResult> =
		database.withTransaction {
			val snapshot = QualificationSnapshot()
			eventIds.distinct().associateWith { snapshot.qualify(it) }
		}

	override suspend fun qualifyAmbient(eventId: SourceEventId): LocationAmbientQualification = database.withTransaction {
		QualificationSnapshot().qualifyAmbient(eventId)
	}

	override suspend fun qualifyForPurposes(eventId: SourceEventId): LocationPurposeQualification =
		database.withTransaction {
			val snapshot = QualificationSnapshot()
			val ambient = snapshot.qualifyAmbient(eventId)
			LocationPurposeQualification(ambient, if (ambient.isAmbientOnly()) {
				null
			} else {
				snapshot.qualify(eventId)
			})
		}

	/** Bounded memo for the current delivery/run only, inside the surrounding Room transaction. */
	private inner class QualificationSnapshot {
		private var lastPhysical: LocationPhysicalEvidence? = null
		private val delivery = LocationDeliverySnapshot()
		private val plans = LocationPlanSnapshot(database, planCodec)
		private var lastTimeline: Pair<SourceServiceRunEntity, LocationManifestTimeline>? = null

		suspend fun physical(eventId: SourceEventId): LocationPhysicalEvidence {
			lastPhysical?.takeIf { it.wal.eventId == eventId.value }?.let { return it }
			return physicalReader.authenticate(database, payloadCodec, eventId, delivery)
				.also { lastPhysical = it }
		}

		suspend fun qualify(eventId: SourceEventId): LocationWalAdapterResult = try {
			val physical = physical(eventId)
			LocationCaptureQualification(database, plans, bootClockDomainProvider, ::hasExactQualifiedMembership)
				.qualify(physical, ::manifestTimeline)
		} catch (failure: LocationPhysicalEvidenceRejected) {
			rejected(failure.reason)
		}

		suspend fun qualifyAmbient(eventId: SourceEventId): LocationAmbientQualification = try {
			database.qualifyAmbientLocationPhysical(
					physical(eventId), plans::registration, ::hasExactQualifiedAmbientMembership, bootClockDomainProvider,
			)
		} catch (failure: LocationPhysicalEvidenceRejected) {
			LocationAmbientQualification.Rejected(failure.reason)
		}

		suspend fun manifestTimeline(run: SourceServiceRunEntity): LocationManifestTimeline {
			lastTimeline?.takeIf { it.first == run }?.let { return it.second }
			val manifests = database.sourceSessionDao().manifestsForServiceRun(run.serviceRunId, MAX_MANIFESTS_PER_RUN + 1)
			if (manifests.size > MAX_MANIFESTS_PER_RUN || !SessionManifestIntegrity.hasValidServiceRunTimeline(run, manifests)) {
				rejectLocation(LocationWalAdapterRejection.MANIFEST_TIMELINE_UNVERIFIABLE)
			}
			val sources = database.trackingHistoryReadDao().manifestSources(
				listOf(run.serviceRunId), MAX_MANIFEST_SOURCE_ROWS + 1,
			)
			val groupedSources = sources.groupBy { it.logicalTrackingId to it.manifestRevision }
			if (sources.size > MAX_MANIFEST_SOURCE_ROWS || manifests.any {
				!SessionManifestIntegrity.verify(it, groupedSources[it.logicalTrackingId to it.manifestRevision].orEmpty())
			}) {
				rejectLocation(LocationWalAdapterRejection.MANIFEST_TIMELINE_UNVERIFIABLE)
			}
			return LocationManifestTimeline(manifests, sources).also { lastTimeline = run to it }
		}
	}


	/** Ingress narrows eligibility independently for each fix in a batched physical delivery. */
	private fun hasExactQualifiedMembership(wal: SourceEventWalEntity, authorization: SourceAuthorizationSnapshot,
		demands: List<SourceDemandEntity>): Boolean {
		val eligible = qualifiedLocationMembers(wal, authorization, demands) ?: return false
		val captures = eligible.filter { it.purpose == SourceBrokerPurpose.SESSION_CAPTURE && it.persistenceEligible }
		if (captures.size > 1) {
			return false
		}
		return wal.matchesQualifiedCapture(captures.singleOrNull())
	}

	private fun hasExactQualifiedAmbientMembership(wal: SourceEventWalEntity, authorization: SourceAuthorizationSnapshot,
		demands: List<SourceDemandEntity>): Boolean = qualifiedLocationMembers(wal, authorization, demands)?.any {
			it.purpose == SourceBrokerPurpose.AMBIENT_PRODUCT && it.persistenceEligible
		} == true

	/** Purpose freshness stays shared; session attribution cannot withhold a valid all-day sibling. */
	private fun qualifiedLocationMembers(wal: SourceEventWalEntity, authorization: SourceAuthorizationSnapshot,
		demands: List<SourceDemandEntity>): List<SourceAuthorizationEntity>? {
		val age = wal.receivedElapsedNanos - wal.observedElapsedNanos
		if (age < 0) {
			return null
		}
		val eligible = authorization.authorizedMembers.filter { member ->
			val demand = demands.singleOrNull { it.demandId == member.demandId } ?: return@filter false
			age <= runCatching {
				Math.multiplyExact(demand.maximumAgeMs, LOCATION_WAL_NANOS_PER_MILLISECOND)
			}.getOrDefault(Long.MAX_VALUE)
		}
		val mask = eligible.fold(0L) { bits, member ->
            bits or SourceBrokerPurpose.mask(requireNotNull(member.purpose)) }
		if (mask == 0L || mask != wal.authorizationPurposeEligibilityMask) {
			return null
		}
		return eligible
	}

	private fun SourceEventWalEntity.matchesQualifiedCapture(capture: SourceAuthorizationEntity?): Boolean =
		logicalTrackingId == capture?.logicalTrackingId && serviceRunId == capture?.serviceRunId &&
			sourcePolicyRevision == capture?.sourcePolicyRevision &&
			captureConsentEpoch == capture?.consentEpoch &&
			sessionManifestRevision == capture?.manifestRevision &&
			lifecycleLeaseGeneration == capture?.lifecycleLeaseGeneration &&
			planAttribution == (if (capture == null) {
				PlanAttribution.RECEIVE_TIME_ONLY
			} else {
				PlanAttribution.CAPTURED_REGISTRATION
			}).ordinal

	companion object {
		private const val LOCATION_SOURCE = 1
		// DataOutputStream.writeUTF permits 65,535 provider bytes; nullable accuracy adds one flag.
		internal const val MAX_LOCATION_PAYLOAD_BYTES = 65_535 + 52
		private const val MAX_MANIFESTS_PER_RUN = 256
		private const val MAX_MANIFEST_SOURCE_ROWS = 4_096
	}
}

private data class LocationDeliveryKey(val epoch: Long, val clock: String, val identity: String)
private class LocationDeliverySnapshot {
	var unitsByEventId: Map<String, LocationPhysicalEvidence> = emptyMap()
}

internal fun rejectLocation(reason: LocationWalAdapterRejection): Nothing =
	throw LocationPhysicalEvidenceRejected(reason)

internal data class LocationPhysicalEvidence(
	val wal: SourceEventWalEntity,
	val payload: LocationFixPayload,
	val deliveryIdentity: SourceDeliveryIdentity,
)

internal class LocationPhysicalEvidenceRejected(val reason: LocationWalAdapterRejection) : IllegalStateException()

/** One bounded physical-delivery check shared by session and all-day Location qualification. */
// One canonical Location delivery reader owns its bounded queries, protocol checks and codec phases.
@Suppress("TooManyFunctions")
private class LocationWalPhysicalEvidenceReader {
	private val canonicalPayloads = LocationDeliveryPayloadMemo()

	suspend fun authenticate(
		database: AppDatabase,
		payloadCodec: SourcePayloadCodec,
		eventId: SourceEventId,
		snapshot: LocationDeliverySnapshot,
	): LocationPhysicalEvidence {
		// Siblings in this Room transaction were already read and authenticated together.
		// Sequence identity is still checked when a sibling is selected for qualification.
		snapshot.unitsByEventId[eventId.value]?.let { sibling ->
			authenticateSelectedSequence(database.sourceEventWalDao(), sibling.wal)
			return sibling
		}
		val loaded = loadDelivery(database.sourceEventWalDao(), eventId)
		val decodedDelivery = canonicalPayloads.verifiedCompleteDelivery(loaded.members, loaded.selected)
			?: authenticateDelivery(payloadCodec, loaded)
		snapshot.unitsByEventId = decodedDelivery.associate { unit ->
			unit.wal.eventId to LocationPhysicalEvidence(unit.wal, unit.payload, loaded.identity)
		}
		return snapshot.unitsByEventId[eventId.value]
			?: reject(LocationWalAdapterRejection.MALFORMED_DELIVERY)
	}

	private fun authenticateDelivery(
		payloadCodec: SourcePayloadCodec,
		loaded: LoadedDelivery,
	): List<DecodedLocationDeliveryUnit> {
		val decodedDelivery = decodeAndAuthenticateDelivery(payloadCodec, loaded.members, loaded.selected)
			?: reject(LocationWalAdapterRejection.MALFORMED_DELIVERY)
		// Admission and retention may leave a sparse batch; every retained point keeps its own proof.
		if (decodedDelivery.size == loaded.selected.deliveryUnitCount) {
			if (sourceDeliveryIdentity(canonicalDeliveryBytes(decodedDelivery)).value != loaded.identity.value) {
				reject(LocationWalAdapterRejection.DELIVERY_IDENTITY_MISMATCH)
			}
			canonicalPayloads.rememberCompleteDelivery(decodedDelivery)
		}
		return decodedDelivery
	}

	private suspend fun loadSelectedPreflight(
		walDao: SourceEventWalDao,
		eventId: SourceEventId,
	): SourceEventWalPayloadPreflightRow {
		val selected = walDao.payloadPreflightByEventId(eventId.value)
			?: reject(LocationWalAdapterRejection.MISSING_EVENT)
		if (selected.sourceKind != LOCATION_SOURCE) {
			reject(LocationWalAdapterRejection.WRONG_SOURCE)
		}
		if (selected.payloadBytes > MAX_LOCATION_PAYLOAD_BYTES) {
			reject(LocationWalAdapterRejection.DELIVERY_TOO_LARGE)
		}
		if (selected.payloadBytes <= 0L) {
			reject(LocationWalAdapterRejection.MALFORMED_DELIVERY)
		}
		return selected
	}

	private suspend fun loadSelected(
		walDao: SourceEventWalDao,
		preflight: SourceEventWalPayloadPreflightRow,
	): SourceEventWalEntity {
		val wal = walDao.boundedPayloadByEventId(preflight.eventId, MAX_LOCATION_PAYLOAD_BYTES)
			?: reject(LocationWalAdapterRejection.MALFORMED_DELIVERY)
		authenticateSelected(wal, preflight)
		return wal
	}

	private fun authenticateSelected(wal: SourceEventWalEntity, preflight: SourceEventWalPayloadPreflightRow) {
		if (!wal.matchesSelectedPreflight(preflight)) {
			reject(LocationWalAdapterRejection.MALFORMED_DELIVERY)
		}
		if (!wal.hasQualifiedIntegrity()) {
			reject(LocationWalAdapterRejection.WAL_INTEGRITY_MISMATCH)
		}
		if (wal.payloadVersion !in SUPPORTED_LOCATION_PAYLOAD_VERSIONS) {
			reject(LocationWalAdapterRejection.UNSUPPORTED_PAYLOAD)
		}
	}

	@Suppress("ComplexCondition")
	private fun SourceEventWalEntity.matchesSelectedPreflight(preflight: SourceEventWalPayloadPreflightRow): Boolean =
		eventId == preflight.eventId && sourceKind == preflight.sourceKind &&
			capturedCollectedDataEpoch == preflight.capturedCollectedDataEpoch && clockDomainId == preflight.clockDomainId &&
			deliveryIdentity == preflight.deliveryIdentity && deliveryUnitIndex == preflight.deliveryUnitIndex &&
			deliveryUnitCount == preflight.deliveryUnitCount && payload.size.toLong() == preflight.payloadBytes &&
			matchesSequencePreflight(preflight)

	private fun SourceEventWalEntity.matchesSequencePreflight(preflight: SourceEventWalPayloadPreflightRow): Boolean =
		sourceInstanceId == preflight.sourceInstanceId && sourceSequence == preflight.sourceSequence &&
			admissionOrdinal == preflight.admissionOrdinal && integrityIdentity == preflight.integrityIdentity

	private suspend fun authenticateSelectedSequence(walDao: SourceEventWalDao, wal: SourceEventWalEntity) =
		walDao.authenticateSelectedSequence(
			wal.sourceInstanceId, wal.sourceSequence, wal.eventId, wal.admissionOrdinal, wal.integrityIdentity,
		)

	private suspend fun SourceEventWalDao.authenticateSelectedSequence(
		sourceInstanceId: String,
		sourceSequence: Long,
		eventId: String,
		admissionOrdinal: Long,
		integrityIdentity: String,
	) {
		if (sourceSequence !in 0L..MAX_DURABLE_SOURCE_SEQUENCE) {
			reject(LocationWalAdapterRejection.SOURCE_SEQUENCE_MISMATCH)
		}
		val sequenceRow = identityBySourceSequence(LOCATION_SOURCE, sourceInstanceId, sourceSequence)
		if (sequenceRow?.eventId != eventId || sequenceRow.admissionOrdinal != admissionOrdinal ||
			sequenceRow.integrityIdentity != integrityIdentity
		) {
			reject(LocationWalAdapterRejection.SOURCE_SEQUENCE_MISMATCH)
		}
	}

	private suspend fun loadDelivery(walDao: SourceEventWalDao, eventId: SourceEventId): LoadedDelivery {
		val selected = loadSelectedPreflight(walDao, eventId)
		val singleton = if (selected.deliveryUnitCount == 1) {
			loadSelected(walDao, selected)
		} else {
			null
		}
		val (identity, preflight) = try {
			walDao.authenticateSelectedSequence(
				selected.sourceInstanceId, selected.sourceSequence, selected.eventId,
				selected.admissionOrdinal, selected.integrityIdentity,
			)
			loadDeliveryPreflight(walDao, selected)
		} catch (failure: LocationPhysicalEvidenceRejected) {
			// Selected integrity and version take precedence over a sequence or sibling failure.
			if (singleton == null) {
				loadSelected(walDao, selected)
			}
			throw failure
		}

		val delivery = if (preflight.size == 1) {
			listOf(singleton ?: loadSelected(walDao, selected))
		} else {
			walDao.deliveryEventsWithBoundedPayload(
				sourceKind = LOCATION_SOURCE,
				collectedDataEpoch = selected.capturedCollectedDataEpoch,
				clockDomainId = selected.clockDomainId,
				deliveryIdentity = identity.value,
				maximumPayloadBytes = MAX_LOCATION_PAYLOAD_BYTES,
				limit = MAX_LOCATION_DELIVERY_UNITS + 1,
			)
		}
		val wal = delivery.singleOrNull { it.eventId == eventId.value }
			?: reject(LocationWalAdapterRejection.MALFORMED_DELIVERY)
		if (delivery.size > 1) {
			authenticateSelected(wal, selected)
		}
		authenticateDeliveryPreflight(delivery, preflight)
		return LoadedDelivery(identity, wal, delivery)
	}

	private fun authenticateDeliveryPreflight(
		delivery: List<SourceEventWalEntity>,
		preflight: List<SourceEventWalDeliveryPayloadPreflightRow>,
	) {
		if (delivery.size != preflight.size) {
			reject(LocationWalAdapterRejection.MALFORMED_DELIVERY)
		}
		if (delivery.indices.any { index ->
			val row = delivery[index]
			val expected = preflight[index]
			row.eventId != expected.eventId || row.deliveryUnitIndex != expected.deliveryUnitIndex ||
				row.deliveryUnitCount != expected.deliveryUnitCount ||
				row.payload.size.toLong() != expected.payloadBytes
		}) {
			reject(LocationWalAdapterRejection.MALFORMED_DELIVERY)
		}
	}

	private suspend fun loadDeliveryPreflight(
		walDao: SourceEventWalDao,
		selected: SourceEventWalPayloadPreflightRow,
	): Pair<SourceDeliveryIdentity, List<SourceEventWalDeliveryPayloadPreflightRow>> {
		val identity = selected.deliveryIdentity?.let { value ->
			runCatching { SourceDeliveryIdentity(value) }.getOrNull()
		} ?: reject(LocationWalAdapterRejection.INCOMPLETE_CAPTURE_BINDING)
		val unitCount = validatedDeliveryUnitCount(selected)
		val preflight = walDao.deliveryPayloadPreflight(
			sourceKind = LOCATION_SOURCE,
			collectedDataEpoch = selected.capturedCollectedDataEpoch,
			clockDomainId = selected.clockDomainId,
			deliveryIdentity = identity.value,
			limit = MAX_LOCATION_DELIVERY_UNITS + 1,
		)
		if (preflight.size > MAX_LOCATION_DELIVERY_UNITS ||
			preflight.any { it.payloadBytes > MAX_LOCATION_PAYLOAD_BYTES }
		) {
			reject(LocationWalAdapterRejection.DELIVERY_TOO_LARGE)
		}
		if (preflight.size !in 1..unitCount ||
			preflight.any { it.payloadBytes <= 0L || it.deliveryUnitCount != unitCount }
		) {
			reject(LocationWalAdapterRejection.MALFORMED_DELIVERY)
		}
		if (!hasOrderedDeliveryIndexes(preflight.map { it.deliveryUnitIndex }, unitCount) ||
			preflight.singleOrNull { it.deliveryUnitIndex == selected.deliveryUnitIndex }?.eventId != selected.eventId
		) {
			reject(LocationWalAdapterRejection.MALFORMED_DELIVERY)
		}
		return identity to preflight
	}

	private fun validatedDeliveryUnitCount(selected: SourceEventWalPayloadPreflightRow): Int {
		val unitIndex = selected.deliveryUnitIndex
		val unitCount = selected.deliveryUnitCount
		if (unitIndex == null || unitCount == null || unitIndex !in 0 until unitCount) {
			reject(LocationWalAdapterRejection.INCOMPLETE_CAPTURE_BINDING)
		}
		if (unitCount > MAX_LOCATION_DELIVERY_UNITS) {
			reject(LocationWalAdapterRejection.DELIVERY_TOO_LARGE)
		}
		return unitCount
	}

	private data class LoadedDelivery(
		val identity: SourceDeliveryIdentity,
		val selected: SourceEventWalEntity,
		val members: List<SourceEventWalEntity>,
	)

	private fun decodeAndAuthenticateDelivery(
		payloadCodec: SourcePayloadCodec,
		delivery: List<SourceEventWalEntity>,
		target: SourceEventWalEntity,
	): List<DecodedLocationDeliveryUnit>? {
		if (!hasValidDeliveryStructure(delivery, target)) {
			return null
		}
		val declaredCount = requireNotNull(target.deliveryUnitCount)
		return delivery.map { row ->
			if (!row.matchesDeliveryBinding(target, declaredCount)) {
				return null
			}
			val payload = canonicalPayloads.authenticate(payloadCodec, row) ?: return null
			DecodedLocationDeliveryUnit(row, payload)
		}
	}

	// Ordered metadata rejection keeps index, cardinality and checked sequence bounds together.
	@Suppress("ReturnCount")
	private fun hasValidDeliveryStructure(
		delivery: List<SourceEventWalEntity>,
		target: SourceEventWalEntity,
	): Boolean {
		val declaredCount = target.deliveryUnitCount ?: return false
		val targetIndex = target.deliveryUnitIndex ?: return false
		if (declaredCount !in 1..MAX_LOCATION_DELIVERY_UNITS || targetIndex !in 0 until declaredCount ||
			delivery.size !in 1..declaredCount ||
			!hasOrderedDeliveryIndexes(delivery.map { it.deliveryUnitIndex }, declaredCount)
		) {
			return false
		}
		return hasOrderedDeliverySequences(delivery, declaredCount)
	}

	private fun hasOrderedDeliveryIndexes(indexes: List<Int?>, declaredCount: Int): Boolean =
		indexes.all { it != null && it in 0 until declaredCount } &&
			indexes.filterNotNull().let { it == it.distinct().sorted() }

	private fun hasOrderedDeliverySequences(delivery: List<SourceEventWalEntity>, declaredCount: Int): Boolean {
		val firstSequence = delivery.first().sourceSequence
		if (firstSequence < 0L || delivery.last().sourceSequence > MAX_DURABLE_SOURCE_SEQUENCE ||
			delivery.zipWithNext().any { (prior, next) -> prior.sourceSequence >= next.sourceSequence }
		) {
			return false
		}
		if (delivery.size < declaredCount) {
			return true
		}
		val lastSequence = runCatching {
			Math.addExact(firstSequence, declaredCount.toLong() - 1L)
		}.getOrNull() ?: return false
		return delivery.last().sourceSequence == lastSequence
	}

	// One saved delivery-binding tuple; checks stay ordered and short-circuit before decoding.
	@Suppress("CyclomaticComplexMethod", "ComplexCondition")
	private fun SourceEventWalEntity.matchesDeliveryBinding(
		target: SourceEventWalEntity,
		declaredCount: Int,
	): Boolean = !(
		payload.size !in 1..MAX_LOCATION_PAYLOAD_BYTES ||
		!hasQualifiedIntegrity() || deliveryUnitCount != declaredCount ||
		deliveryIdentity != target.deliveryIdentity || sourceKind != LOCATION_SOURCE ||
		payloadVersion != target.payloadVersion ||
		providerDedupKey != null || admissionOrdinal <= 0L ||
		sourceInstanceId != target.sourceInstanceId ||
		registrationGeneration != target.registrationGeneration ||
		physicalConfigurationFingerprint != target.physicalConfigurationFingerprint ||
		configRevision != target.configRevision ||
		capturedCollectedDataEpoch != target.capturedCollectedDataEpoch ||
		clockDomainId != target.clockDomainId || activityAutomationEpoch != null ||
		observedIntervalStartNanos != observedElapsedNanos ||
		receivedElapsedNanos < observedElapsedNanos ||
		(payloadVersion >= LOCATION_MOCK_PROVENANCE_PAYLOAD_VERSION &&
			receivedWallTimeMs == null) ||
		receivedWallTimeMs != target.receivedWallTimeMs ||
		wallTimeMs == null || wallTimeUncertaintyMs == null ||
		wallTimeUncertaintyMs !in 0L..1L
	)

	private fun canonicalDeliveryBytes(units: List<DecodedLocationDeliveryUnit>): ByteArray =
		ByteArrayOutputStream().use { bytes ->
			DataOutputStream(bytes).use { output ->
				val payloadVersion = units.first().wal.payloadVersion
				output.writeInt(LOCATION_DELIVERY_MAGIC)
				output.writeInt(
                    if (payloadVersion >= LOCATION_OPTIONAL_ACCURACY_PAYLOAD_VERSION) {
                        LOCATION_OPTIONAL_ACCURACY_DELIVERY_VERSION
                    } else if (payloadVersion >= LOCATION_MOCK_PROVENANCE_PAYLOAD_VERSION) {
						LOCATION_MOCK_PROVENANCE_DELIVERY_VERSION
					} else {
						LOCATION_LEGACY_DELIVERY_VERSION
					},
				)
				output.writeInt(units.size)
				units.forEach { unit ->
					val row = unit.wal
					val payload = unit.payload
					val providerBytes = payload.provider.encodeToByteArray()
					output.writeInt(providerBytes.size)
					output.write(providerBytes)
					output.writeLong(row.observedElapsedNanos)
					output.writeLong(if (row.wallTimeUncertaintyMs == DERIVED_WALL_UNCERTAINTY_MS) {
						0L
					} else {
						requireNotNull(row.wallTimeMs)
					})
					output.writeLong(java.lang.Double.doubleToRawLongBits(payload.latitudeDegrees))
					output.writeLong(java.lang.Double.doubleToRawLongBits(payload.longitudeDegrees))
					if (payloadVersion >= LOCATION_OPTIONAL_ACCURACY_PAYLOAD_VERSION) {
						output.writeOptionalFloat(payload.horizontalAccuracyMeters)
					} else {
						output.writeInt(java.lang.Float.floatToRawIntBits(requireNotNull(payload.horizontalAccuracyMeters)))
					}
					output.writeOptionalDouble(payload.altitudeMeters)
					output.writeOptionalFloat(payload.verticalAccuracyMeters)
					output.writeOptionalFloat(payload.speedMetersPerSecond)
					output.writeOptionalFloat(payload.bearingDegrees)
					if (payloadVersion >= LOCATION_MOCK_PROVENANCE_PAYLOAD_VERSION) {
						output.writeBoolean(requireNotNull(payload.isMock))
					}
				}
			}
			bytes.toByteArray()
		}

	private fun DataOutputStream.writeOptionalDouble(value: Double?) {
		writeBoolean(value != null)
		if (value != null) {
			writeLong(java.lang.Double.doubleToRawLongBits(value))
		}
	}

	private fun DataOutputStream.writeOptionalFloat(value: Float?) {
		writeBoolean(value != null)
		if (value != null) {
			writeInt(java.lang.Float.floatToRawIntBits(value))
		}
	}

	private companion object {
		private const val LOCATION_SOURCE = 1
		private const val MAX_LOCATION_PAYLOAD_BYTES = LocationWalQualificationAdapter.MAX_LOCATION_PAYLOAD_BYTES
		private const val MAX_LOCATION_DELIVERY_UNITS = 256
		private const val MAX_DURABLE_SOURCE_SEQUENCE = Long.MAX_VALUE - 1L
		private const val LOCATION_DELIVERY_MAGIC = 0x4c4f4342
		private const val LOCATION_LEGACY_DELIVERY_VERSION = 1
		private const val LOCATION_MOCK_PROVENANCE_DELIVERY_VERSION = 2
		private const val LOCATION_OPTIONAL_ACCURACY_DELIVERY_VERSION = 3
		private const val DERIVED_WALL_UNCERTAINTY_MS = 1L
		private val SUPPORTED_LOCATION_PAYLOAD_VERSIONS =
			setOf(LOCATION_LEGACY_DELIVERY_VERSION, LOCATION_MOCK_PROVENANCE_PAYLOAD_VERSION,
				LOCATION_OPTIONAL_ACCURACY_PAYLOAD_VERSION)
	}

	private fun reject(reason: LocationWalAdapterRejection): Nothing =
		throw LocationPhysicalEvidenceRejected(reason)

}

private data class DecodedLocationDeliveryUnit(
	val wal: SourceEventWalEntity,
	val payload: LocationFixPayload,
)

/**
 * Keeps successful payload comparisons and a matching complete-delivery proof under one byte budget.
 * A proof is usable only with freshly read rows. Qualification and writer authority stay in Room.
 */
private class LocationDeliveryPayloadMemo {
	private var delivery: LocationDeliveryKey? = null
	private var retainedBytes = 0
	private val payloads = mutableMapOf<Int, DecodedPayload>()
	private var completeDelivery: List<DecodedLocationDeliveryUnit>? = null

	@Synchronized
	fun verifiedCompleteDelivery(
		members: List<SourceEventWalEntity>,
		selected: SourceEventWalEntity,
	): List<DecodedLocationDeliveryUnit>? {
		val proof = completeDelivery ?: return null
		val selectedIndex = requireNotNull(selected.deliveryUnitIndex)
		if (members.size != proof.size || members.getOrNull(selectedIndex) !== selected) {
			return null
		}
		// The reader has checked the fresh selected preflight and sequence. A complete delivery's
		// binding tuple is shared by every member, so exact ordered equality also proves sibling selection.
		return members.mapIndexed { index, row ->
			val proven = proof[index]
			if (!proven.wal.hasSamePersistedValueAs(row)) {
				return null
			}
			DecodedLocationDeliveryUnit(row, proven.payload)
		}
	}

	@Synchronized
	fun rememberCompleteDelivery(units: List<DecodedLocationDeliveryUnit>) {
		if (units.size <= 1 || delivery != units.first().wal.deliveryKey()) {
			return
		}
		completeDelivery = units.mapIndexed { index, unit ->
			val cached = payloads[index]?.takeIf { it.matches(unit.wal) } ?: return
			// Share the memo's private byte copies. An over-budget delivery cannot form a full proof.
			DecodedLocationDeliveryUnit(unit.wal.copy(payload = cached.bytes), cached.payload)
		}
	}

	private fun SourceEventWalEntity.hasSamePersistedValueAs(other: SourceEventWalEntity): Boolean =
		qualityConfidence?.toRawBits() == other.qualityConfidence?.toRawBits() &&
		this == other.copy(payload = payload) && payload.contentEquals(other.payload)

	private fun SourceEventWalEntity.deliveryKey(): LocationDeliveryKey? = deliveryIdentity?.let {
		LocationDeliveryKey(capturedCollectedDataEpoch, clockDomainId, it)
	}

	@Synchronized
	fun authenticate(codec: SourcePayloadCodec, row: SourceEventWalEntity): LocationFixPayload? {
		val key = row.deliveryKey()
		val unit = row.deliveryUnitIndex
		if (key == null || unit == null) {
			return compareCanonicalPayload(codec, row)
		}
		if (delivery != key) {
			completeDelivery = null
			payloads.clear()
			retainedBytes = 0
			delivery = key
		}
		val existing = payloads[unit]
		if (existing != null && existing.matches(row)) {
			return existing.payload
		}
		val payload = compareCanonicalPayload(codec, row) ?: return null
		retain(unit, row, payload)
		return payload
	}

	private fun retain(unit: Int, row: SourceEventWalEntity, payload: LocationFixPayload) {
		val previousBytes = payloads[unit]?.bytes?.size ?: 0
		if (unit !in 0 until MAX_CACHED_UNITS || row.payload.size - previousBytes > MAX_CACHED_BYTES - retainedBytes) {
			return
		}
		completeDelivery = null
		payloads[unit] = DecodedPayload(
			row.payloadVersion, row.deliveryUnitCount, row.payloadChecksum, row.payload.copyOf(), payload,
		)
		retainedBytes += row.payload.size - previousBytes
	}

	private fun compareCanonicalPayload(codec: SourcePayloadCodec, row: SourceEventWalEntity): LocationFixPayload? =
		runCatching {
			val payload = codec.decode(SourceKind.LOCATION, row.payloadVersion, row.payload) as? LocationFixPayload
				?: return null
			val canonical = codec.encode(payload, row.payloadVersion)
			payload.takeIf { canonical.checksum == row.payloadChecksum && canonical.bytes.contentEquals(row.payload) }
		}.onFailure { failure ->
			if (failure is CancellationException) {
				throw failure
			}
		}.getOrNull()

	private class DecodedPayload(
		val version: Int,
		val unitCount: Int?,
		val checksum: String,
		val bytes: ByteArray,
		val payload: LocationFixPayload,
	) {
		fun matches(row: SourceEventWalEntity): Boolean = version == row.payloadVersion &&
			unitCount == row.deliveryUnitCount && checksum == row.payloadChecksum && bytes.contentEquals(row.payload)
	}

	private companion object {
		const val MAX_CACHED_UNITS = 256
		const val MAX_CACHED_BYTES = 1_048_576
	}
}

internal fun LocationPlan.maximumLocationEvidenceAgeNanos(): Long {
	val maximumAgeMs = if (adaptiveProfileVersion == 1) {
		ADAPTIVE_PROVIDER_ITEM_MAXIMUM_AGE_MS
	} else {
		maxOf(requestedIntervalMs, maximumBatchDelayMs).coerceAtLeast(1L)
	}
	return if (maximumAgeMs > Long.MAX_VALUE / LOCATION_WAL_NANOS_PER_MILLISECOND) {
		Long.MAX_VALUE
	} else {
		maximumAgeMs * LOCATION_WAL_NANOS_PER_MILLISECOND
	}
}

internal fun LocationPlan.hasSupportedHistoricalShape(): Boolean =
	requestedIntervalMs > 0L && minimumUpdateIntervalMs >= 0L &&
		minimumUpdateIntervalMs <= requestedIntervalMs &&
		minimumDisplacementMeters.isFinite() && minimumDisplacementMeters >= 0f &&
		maximumBatchDelayMs >= 0L && (probeDurationMs == null || probeDurationMs > 0L)

internal fun LocationPlan.canonicalAcquisitionMode(): LocationAcquisitionMode = when (backend) {
	LocationBackend.FUSED -> LocationAcquisitionMode.FUSED
	LocationBackend.FRAMEWORK -> when (mode) {
		LocationMode.PASSIVE -> LocationAcquisitionMode.PLATFORM_PASSIVE
		LocationMode.HIGH_ACCURACY, LocationMode.PROBE -> LocationAcquisitionMode.PLATFORM_GPS
		else -> LocationAcquisitionMode.UNKNOWN // Existing wire enum has no network-provider label.
	}
}

internal fun LocationPlan.canonicalRequestPriority(): LocationRequestPriority = when (mode) {
	LocationMode.DISABLED -> LocationRequestPriority.UNKNOWN
	LocationMode.PASSIVE -> LocationRequestPriority.PASSIVE
	LocationMode.LOW_POWER -> LocationRequestPriority.LOW_POWER
	LocationMode.BALANCED -> LocationRequestPriority.BALANCED
	LocationMode.HIGH_ACCURACY,
	LocationMode.PROBE,
	-> if (preciseLocationAvailable) {
		LocationRequestPriority.HIGH_ACCURACY
	} else {
		LocationRequestPriority.BALANCED
	}
}

internal fun Int.toLocationPolicyTier(): PolicyTier = when (this) {
	SourceQos.BATTERY_SAVER.stableCode, SourceQos.BALANCED.stableCode -> PolicyTier.ACTIVE
	SourceQos.RESPONSIVE.stableCode -> PolicyTier.PRECISION
	else -> error("Unsupported captured Location QoS $this")
}

internal fun Int.toLocationPolicyName(): String = when (this) {
	SourceQos.BATTERY_SAVER.stableCode -> "SOURCE_QOS_BATTERY_SAVER"
	SourceQos.BALANCED.stableCode -> "SOURCE_QOS_BALANCED"
	SourceQos.RESPONSIVE.stableCode -> "SOURCE_QOS_RESPONSIVE"
	else -> error("Unsupported captured Location QoS $this")
}

private fun rejected(reason: LocationWalAdapterRejection) = LocationWalAdapterResult.Rejected(reason)

internal const val LOCATION_WAL_AUTHORIZATION_MEMBER_LIMIT = 16
internal const val LOCATION_WAL_NANOS_PER_MILLISECOND = 1_000_000L
