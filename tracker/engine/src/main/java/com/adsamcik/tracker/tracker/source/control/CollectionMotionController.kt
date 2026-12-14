package com.adsamcik.tracker.tracker.source.control

import com.adsamcik.tracker.tracker.source.model.ActivityRecognitionPayload
import com.adsamcik.tracker.tracker.source.model.ActivityTransitionPayload
import com.adsamcik.tracker.tracker.source.model.LocationFixPayload
import com.adsamcik.tracker.tracker.source.model.SourceEvidenceCandidate
import com.adsamcik.tracker.tracker.source.model.SourcePayload
import com.adsamcik.tracker.tracker.source.model.SourceQualityFlag
import com.adsamcik.tracker.tracker.source.model.StepCounterWindowPayload
import com.adsamcik.tracker.tracker.source.model.StableActivityTypeCode
import com.adsamcik.tracker.tracker.source.model.SourceKind
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Fuses cheap, independent evidence before changing collection cost.
 *
 * Missing location fixes are deliberately not evidence of being stationary. In particular, a
 * vehicle classification survives a bounded GPS outage (for example a tunnel). Only fresh primary
 * evidence can renew that hold; radio changes and pressure drift do not prove renewed movement.
 */
@Singleton
class CollectionMotionController @Inject constructor() {
	private val lock = Any()
	private val _policy = MutableStateFlow(CollectionMotionPolicy.unrestricted())
	val policy: StateFlow<CollectionMotionPolicy> = _policy.asStateFlow()
	private val _locationBatchingExpiresAtNanos = MutableStateFlow<Long?>(null)
	internal val locationBatchingExpiresAtNanos: StateFlow<Long?> = _locationBatchingExpiresAtNanos.asStateFlow()

	private var session: ActiveMotionSession? = null

	/** One authorized collection owner can span background work and joins/leaves of live focus. */
	fun configureScope(scopeId: String, clockDomainId: String, effectiveSinceNanos: Long) = synchronized(lock) {
		require(scopeId.isNotBlank() && clockDomainId.isNotBlank() && effectiveSinceNanos >= 0L)
		val previous = session
		if (previous?.serviceRunId == scopeId && previous.clockDomainId == clockDomainId &&
			previous.startedElapsedRealtimeNanos == effectiveSinceNanos && !previous.sessionBound
		) {
			return@synchronized
		}
		session = ActiveMotionSession(scopeId, scopeId, effectiveSinceNanos, sessionBound = false,
			clockDomainId = clockDomainId)
		_policy.value = CollectionMotionPolicy.awaitingEvidence()
		_locationBatchingExpiresAtNanos.value = null
	}

	/** Stops motion adaptation only when this identifier matches the active collection scope. */
	fun stopScope(scopeId: String) = stopSession(scopeId)

	/** Caller has already matched the transient helper's exact current authority and registration. */
	fun onMotionAssistance(
		scopeId: String,
		clockDomainId: String,
		observedElapsedRealtimeNanos: Long,
		receivedElapsedRealtimeNanos: Long,
		activityType: Int,
		transitionType: Int,
	) = synchronized(lock) {
		val active = session ?: return@synchronized
		if (active.serviceRunId != scopeId || !active.acceptTime(clockDomainId,
			observedElapsedRealtimeNanos, receivedElapsedRealtimeNanos, MOTION_HINT_MAX_AGE_NANOS)
		) {
			return@synchronized
		}
		active.onActivityTransition(ActivityTransitionPayload(activityType, transitionType,
			observedElapsedRealtimeNanos), observedElapsedRealtimeNanos)
		publish(active)
	}

	fun startSession(
		logicalTrackingId: String,
		serviceRunId: String,
		startedElapsedRealtimeNanos: Long,
		initialMotion: Boolean = false,
	) = synchronized(lock) {
		require(logicalTrackingId.isNotBlank())
		require(serviceRunId.isNotBlank())
		require(startedElapsedRealtimeNanos >= 0L)
		val active = ActiveMotionSession(logicalTrackingId, serviceRunId, startedElapsedRealtimeNanos)
		if (initialMotion) {
			active.markMoving(startedElapsedRealtimeNanos, MotionPolicyReason.ACTIVITY_TRANSITION)
		}
		session = active
		publish(active)
	}

	fun stopSession(serviceRunId: String) = synchronized(lock) {
		if (session?.serviceRunId != serviceRunId) {
			return@synchronized
		}
		session = null
		_policy.value = CollectionMotionPolicy.unrestricted()
		_locationBatchingExpiresAtNanos.value = null
	}

	fun onDurableEvidence(candidate: SourceEvidenceCandidate<*>) = synchronized(lock) {
		val active = session ?: return@synchronized
		if (active.sessionBound && (candidate.logicalTrackingId?.value != active.logicalTrackingId ||
			candidate.serviceRunId?.value != active.serviceRunId)
		) {
			return@synchronized
		}
		val payload = candidate.payload
		val stillHint = payload is ActivityRecognitionPayload && payload.activityType == ACTIVITY_STILL ||
			payload is ActivityTransitionPayload && payload.activityType == ACTIVITY_STILL ||
			payload is LocationFixPayload &&
                payload.speedMetersPerSecond?.let { it <= STATIONARY_SPEED_METERS_PER_SECOND } == true
		if (!active.acceptTime(candidate.clockDomainId, candidate.observedElapsedRealtimeNanos,
			candidate.receivedElapsedRealtimeNanos, if (stillHint) {
				STILL_HINT_MAX_AGE_NANOS
			} else {
				MOTION_HINT_MAX_AGE_NANOS
			})
		) {
			return@synchronized
		}
		val at = candidate.observedElapsedRealtimeNanos
		val previousAt = active.latestSourceObservation[candidate.source]
		if (previousAt != null && at <= previousAt && (at < previousAt || !active.hasCompetingActivity(at, payload))) {
			return@synchronized
		}
		active.latestSourceObservation[candidate.source] = at

		when (payload) {
			is ActivityRecognitionPayload -> {
				active.onActivityRecognition(payload, at, candidate.quality.flags.isEmpty())
			}
			is ActivityTransitionPayload -> {
				active.onActivityTransition(payload, at, candidate.quality.flags.isEmpty())
			}
			is StepCounterWindowPayload -> if (payload.deltaCount > 0L) {
				active.markPedestrian(at, MotionPolicyReason.STEP_COUNTER)
			}
			is LocationFixPayload -> {
				active.onLocation(candidate, payload)
				active.locationBatching.observe(candidate, payload, active.latestNowNanos)
			}
			// Radio and Pressure can describe source value/health, but cannot renew primary motion.
			else -> Unit
		}
		publish(active)
	}

	/** Advances hysteresis when no sensor callback arrives; absence of GPS never marks a stop. */
	fun tick(nowElapsedRealtimeNanos: Long) = synchronized(lock) {
		require(nowElapsedRealtimeNanos >= 0L)
		session?.let {
			it.latestNowNanos = maxOf(it.latestNowNanos, nowElapsedRealtimeNanos)
			publish(it)
		}
	}

	internal fun resetLocationBatching() = synchronized(lock) {
		session?.let {
			it.locationBatching.invalidate(it.latestNowNanos)
			publish(it)
		}
	}

	private fun publish(active: ActiveMotionSession) {
		val current = active.policyAt(active.latestNowNanos)
		val expiresAt = active.locationBatching.expiresAt(active.latestNowNanos)
			?.takeIf { current.motionState != CollectionMotionState.VEHICLE &&
				current.motionState != CollectionMotionState.STATIONARY }
		_policy.value = if (expiresAt != null) {
			current.copy(slowStraightLocation = true)
		} else {
			current
		}
		_locationBatchingExpiresAtNanos.value = expiresAt
	}

	private data class ActiveMotionSession(
		val logicalTrackingId: String,
		val serviceRunId: String,
		val startedElapsedRealtimeNanos: Long,
		val sessionBound: Boolean = true,
		var clockDomainId: String? = null,
		var latestNowNanos: Long = startedElapsedRealtimeNanos,
		val latestSourceObservation: MutableMap<SourceKind, Long> = mutableMapOf(),
		var lastVehicleNanos: Long? = null,
		var vehicleExitNanos: Long? = null,
		var lastPedestrianNanos: Long? = null,
		var lastMovingNanos: Long? = null,
		var lastMotionReason: MotionPolicyReason = MotionPolicyReason.AWAITING_EVIDENCE,
		var stationaryCandidateNanos: Long? = null,
		var stationaryConfirmations: Int = 0,
		var lastStationaryConfirmationNanos: Long? = null,
		var previousLocation: TimedLocation? = null,
	) {
		val locationBatching = SlowLocationBatching()
		private val corroboratedStop = CorroboratedStop()

		fun acceptTime(clock: String, observed: Long, received: Long, maximumAge: Long): Boolean {
			if (clockDomainId != null && clockDomainId != clock) {
				return false
			}
			if (observed < startedElapsedRealtimeNanos || received < observed) {
				return false
			}
			val now = maxOf(latestNowNanos, received)
			if (now - observed > maximumAge) {
				return false
			}
			clockDomainId = clock
			latestNowNanos = now
			return true
		}

		// A STILL report and a competing Activity event can share a provider observation time.
		fun hasCompetingActivity(at: Long, payload: SourcePayload): Boolean {
			if (!corroboratedStop.usesStillAt(at)) {
				return false
			}
			return when (payload) {
				is ActivityRecognitionPayload -> payload.confidencePercent >= MIN_ACTIVITY_CONFIDENCE &&
					payload.activityType in MOVING_ACTIVITY_TYPES
				is ActivityTransitionPayload -> when (payload.transitionType) {
					TRANSITION_ENTER -> payload.activityType in MOVING_ACTIVITY_TYPES
					TRANSITION_EXIT -> payload.activityType == ACTIVITY_STILL
					else -> false
				}
				else -> false
			}
		}

		fun onActivityRecognition(payload: ActivityRecognitionPayload, at: Long, unflagged: Boolean) {
			if (payload.confidencePercent < MIN_ACTIVITY_CONFIDENCE) {
				return
			}
			when (payload.activityType) {
				ACTIVITY_IN_VEHICLE -> markVehicle(at, MotionPolicyReason.ACTIVITY_RECOGNITION)
				ACTIVITY_ON_BICYCLE -> {
					locationBatching.invalidate(at)
					markMoving(at, MotionPolicyReason.ACTIVITY_RECOGNITION)
				}
				ACTIVITY_RUNNING -> {
					locationBatching.invalidate(at)
					markPedestrian(at, MotionPolicyReason.ACTIVITY_RECOGNITION)
				}
				ACTIVITY_ON_FOOT, ACTIVITY_WALKING ->
					markPedestrian(at, MotionPolicyReason.ACTIVITY_RECOGNITION)
				ACTIVITY_STILL -> if (payload.confidencePercent >= STRONG_STILL_CONFIDENCE) {
					locationBatching.invalidate(at)
					onStillActivity(at, unflagged && payload.confidencePercent >= CORROBORATING_STILL_CONFIDENCE)
				}
			}
		}

		fun onActivityTransition(payload: ActivityTransitionPayload, at: Long, unflagged: Boolean = true) {
			if (payload.transitionType == TRANSITION_ENTER) {
				locationBatching.invalidate(at)
				when (payload.activityType) {
					ACTIVITY_IN_VEHICLE -> markVehicle(at, MotionPolicyReason.ACTIVITY_TRANSITION)
					ACTIVITY_ON_BICYCLE -> markMoving(at, MotionPolicyReason.ACTIVITY_TRANSITION)
					ACTIVITY_ON_FOOT, ACTIVITY_WALKING, ACTIVITY_RUNNING ->
						markPedestrian(at, MotionPolicyReason.ACTIVITY_TRANSITION)
					ACTIVITY_STILL -> onStillActivity(at, unflagged)
				}
			} else if (payload.transitionType == TRANSITION_EXIT) {
				when (payload.activityType) {
					ACTIVITY_IN_VEHICLE -> vehicleExitNanos = at
					ACTIVITY_STILL -> corroboratedStop.onStillExit(at)
				}
			}
		}

		private fun onStillActivity(at: Long, canCorroborate: Boolean) {
			markStationaryCandidate(at)
			if (canCorroborate) {
				corroboratedStop.onStillActivity(at, latestNowNanos)
			}
		}

		fun onLocation(candidate: SourceEvidenceCandidate<*>, payload: LocationFixPayload) {
			val at = candidate.observedElapsedRealtimeNanos
			val accurate = payload.horizontalAccuracyMeters?.let {
				it.isFinite() && it in 0f..MAX_MOTION_LOCATION_ACCURACY_METERS
			} == true
			val speed = payload.speedMetersPerSecond?.takeIf { it.isFinite() && it >= 0f }
			val uncertainty = candidate.locationSpeedAccuracyMetersPerSecond?.takeIf { it.isFinite() && it >= 0f }
			val minimumSpeed = if (speed != null && uncertainty != null) {
				maxOf(0f, speed - uncertainty)
			} else {
				null
			}
			val maximumSpeed = if (speed != null && uncertainty != null) {
				speed + uncertainty
			} else {
				null
			}
			when {
				accurate && minimumSpeed != null && minimumSpeed >= VEHICLE_SPEED_METERS_PER_SECOND ->
					markVehicle(at, MotionPolicyReason.LOCATION_MOTION)
				accurate && minimumSpeed != null && minimumSpeed >= MOVING_SPEED_METERS_PER_SECOND ->
					markMoving(at, MotionPolicyReason.LOCATION_MOTION)
				accurate && previousLocation?.isMeaningfulDisplacement(payload, at) == true ->
					markMoving(at, MotionPolicyReason.LOCATION_MOTION)
				accurate && maximumSpeed != null && maximumSpeed <= STATIONARY_SPEED_METERS_PER_SECOND ->
					markStationaryCandidate(at)
				accurate && maximumSpeed != null && maximumSpeed > STATIONARY_SPEED_METERS_PER_SECOND -> {
					stationaryCandidateNanos = null
					stationaryConfirmations = 0
					lastStationaryConfirmationNanos = null
					corroboratedStop.clearLocationEvidence()
				}
			}
			corroboratedStop.onLocation(candidate, payload, maximumSpeed, latestNowNanos, lastMovingNanos)
			if (accurate && (previousLocation == null || at > previousLocation!!.atNanos)) {
				previousLocation = TimedLocation(payload, at)
			}
		}

		fun markVehicle(at: Long, reason: MotionPolicyReason) {
			if (lastMovingNanos?.let { at < it } == true) {
				return
			}
			locationBatching.invalidate(at)
			lastVehicleNanos = max(lastVehicleNanos ?: Long.MIN_VALUE, at)
			vehicleExitNanos = null
			markMoving(at, reason)
		}

		fun markPedestrian(at: Long, reason: MotionPolicyReason) {
			if (lastMovingNanos?.let { at < it } == true) {
				return
			}
			lastPedestrianNanos = max(lastPedestrianNanos ?: Long.MIN_VALUE, at)
			markMoving(at, reason)
		}

		fun markMoving(at: Long, reason: MotionPolicyReason) {
			if (lastMovingNanos?.let { at < it } == true) {
				return
			}
			lastMovingNanos = max(lastMovingNanos ?: Long.MIN_VALUE, at)
			lastMotionReason = reason
			corroboratedStop.onMovement(at)
			stationaryCandidateNanos = null
			stationaryConfirmations = 0
			lastStationaryConfirmationNanos = null
		}

		fun markStationaryCandidate(at: Long) {
			if (lastMovingNanos?.let { at < it } == true) {
				return
			}
			if (lastStationaryConfirmationNanos?.let { at - it > STILL_HINT_MAX_AGE_NANOS } == true) {
				stationaryCandidateNanos = null
				stationaryConfirmations = 0
				lastStationaryConfirmationNanos = null
			}
			if (stationaryCandidateNanos == null) {
				stationaryCandidateNanos = at
			}
			val previousConfirmation = lastStationaryConfirmationNanos
			if (previousConfirmation == null || at - previousConfirmation >= STATIONARY_CONFIRMATION_SPACING_NANOS) {
				stationaryConfirmations++
				lastStationaryConfirmationNanos = at
			}
		}

		fun policyAt(now: Long): CollectionMotionPolicy {
			val vehicleAt = lastVehicleNanos
			if (vehicleAt != null) {
				val exitedAfterEvidence = vehicleExitNanos?.let { it >= vehicleAt } == true
				val hold = if (exitedAfterEvidence) {
					VEHICLE_EXIT_HOLD_NANOS
				} else {
					VEHICLE_CONTINUITY_NANOS
				}
				if (now - vehicleAt <= hold) {
					return movingPolicy(
						CollectionMotionState.VEHICLE,
						MotionPolicyReason.VEHICLE_CONTINUITY,
						95,
					)
				}
			}
			val quietRadios = corroboratedStop.isConfirmed(now, lastMovingNanos)
			lastPedestrianNanos?.let { if (now - it <= PEDESTRIAN_HOLD_NANOS) {
				return movingPolicy(CollectionMotionState.PEDESTRIAN, lastMotionReason, 90).copy(
					quietRadios = quietRadios,
				)
			} }
			val generalMotionHeld = lastMovingNanos?.let { now - it <= GENERAL_MOTION_HOLD_NANOS } == true
			if (generalMotionHeld) {
				return movingPolicy(CollectionMotionState.MOVING, lastMotionReason, 80).copy(quietRadios = quietRadios)
			}

			val stationarySince = stationaryCandidateNanos
			if (stationarySince != null && hasConfirmedStationaryEvidence(now, stationarySince)) {
				return CollectionMotionPolicy(
					motionState = CollectionMotionState.STATIONARY,
					confidencePercent = 90,
					reason = MotionPolicyReason.STATIONARY_CONFIRMED,
					locationStrategy = LocationCollectionStrategy.LOW_POWER_SENTINEL,
					expensiveNetworkScansAllowed = false,
					continuousPressureAllowed = false,
					lowLatencyStepReporting = false,
				)
			}
			return CollectionMotionPolicy.awaitingEvidence().copy(quietRadios = quietRadios)
		}

		private fun hasConfirmedStationaryEvidence(now: Long, stationarySince: Long): Boolean =
			stationaryConfirmations >= REQUIRED_STATIONARY_CONFIRMATIONS &&
				lastStationaryConfirmationNanos?.let { now - it in 0..STILL_HINT_MAX_AGE_NANOS } == true &&
				now - stationarySince >= STATIONARY_DWELL_NANOS &&
				(lastMovingNanos == null || lastMovingNanos!! <= stationarySince)

		private fun movingPolicy(
			state: CollectionMotionState,
			reason: MotionPolicyReason,
			confidence: Int,
		) = CollectionMotionPolicy(
			motionState = state,
			confidencePercent = confidence,
			reason = reason,
			locationStrategy = LocationCollectionStrategy.FULL_FIDELITY,
			expensiveNetworkScansAllowed = true,
			continuousPressureAllowed = true,
			lowLatencyStepReporting = true,
		)
	}

	/** Stable Location and Activity STILL can pause optional radio polls during the ordinary motion dwell. */
	private class CorroboratedStop {
		private var stillActivityAtNanos: Long? = null
		private var lastStillExitAtNanos = -1L
		private var locationRun: StationaryLocationRun? = null
		private var confirmation: TimedLocation? = null

		fun usesStillAt(at: Long): Boolean = stillActivityAtNanos == at

		fun onStillActivity(at: Long, now: Long) {
			if (at > lastStillExitAtNanos && now - at <= CORROBORATION_MAX_DELIVERY_AGE_NANOS) {
				stillActivityAtNanos = maxOf(stillActivityAtNanos ?: at, at)
			}
		}

		fun onStillExit(at: Long) {
			lastStillExitAtNanos = maxOf(lastStillExitAtNanos, at)
			if (at >= (stillActivityAtNanos ?: -1L)) {
				stillActivityAtNanos = null
				clearLocationEvidence()
			}
		}

		fun onMovement(at: Long) {
			if (at >= (stillActivityAtNanos ?: -1L)) {
				stillActivityAtNanos = null
			}
			clearLocationEvidence()
		}

		fun onLocation(
			candidate: SourceEvidenceCandidate<*>,
			location: LocationFixPayload,
			maximumSpeed: Float?,
			now: Long,
			lastMovingAt: Long?,
		) {
			val at = candidate.observedElapsedRealtimeNanos
			val lastContraryAt = maxOf(lastStillExitAtNanos, lastMovingAt ?: -1L)
			if (at <= lastContraryAt || !canCorroborate(candidate, location, maximumSpeed)) {
				locationRun = null
				return
			}
			if (confirmation?.let { !it.isNear(location) } == true) {
				clearLocationEvidence()
			}
			val nearbyRun = locationRun?.takeIf { it.anchor.isNear(location) }
			val batched = SourceQualityFlag.BATCHED in candidate.quality.flags
			val maxFixAge = if (batched) {
				CORROBORATION_MAX_BATCHED_DELIVERY_AGE_NANOS
			} else {
				CORROBORATION_MAX_DELIVERY_AGE_NANOS
			}
			if (now - at > maxFixAge) {
				// An older fix in the same batch can contradict stillness, but cannot count or renew it.
				locationRun = nearbyRun.takeIf { batched }
				return
			}
			if (nearbyRun == null || at - nearbyRun.latestAt > CORROBORATION_MAX_FIX_GAP_NANOS) {
				locationRun = StationaryLocationRun(TimedLocation(location, at), maxFixAge)
			} else {
				nearbyRun.latestAt = at
				nearbyRun.latestMaxAge = maxFixAge
				nearbyRun.fixCount = minOf(nearbyRun.fixCount + 1, CORROBORATION_MIN_FIXES)
			}
		}

		fun clearLocationEvidence() {
			locationRun = null
			confirmation = null
		}

		fun isConfirmed(now: Long, lastMovingAt: Long?): Boolean {
			val run = locationRun
			if (run != null && hasFreshStillBefore(now, lastMovingAt, run.latestAt) && run.canConfirm(now) &&
				confirmation?.atNanos != run.latestAt
			) {
				confirmation = TimedLocation(run.anchor.payload, run.latestAt)
			}
			// Resume optional polling if live GPS goes quiet before the ordinary dwell completes.
			return confirmation?.let { now - it.atNanos <= CORROBORATION_MAX_FIX_GAP_NANOS } == true
		}

		private fun hasFreshStillBefore(now: Long, lastMovingAt: Long?, fixAt: Long): Boolean =
			stillActivityAtNanos?.let {
				it > (lastMovingAt ?: -1L) && it < fixAt && now - it <= CORROBORATION_MAX_STILL_AGE_NANOS
			} == true

		private fun canCorroborate(
			candidate: SourceEvidenceCandidate<*>, location: LocationFixPayload, maximumSpeed: Float?,
		): Boolean {
			if (candidate.quality.flags.any { it != SourceQualityFlag.BATCHED }) {
				return false
			}
			val accurate = location.horizontalAccuracyMeters?.let {
				it in 0f..CORROBORATION_MAX_ACCURACY_METERS
			} == true
			return location.isMock == false && accurate && maximumSpeed != null &&
				maximumSpeed <= CORROBORATION_MAX_SPEED_METERS_PER_SECOND
		}

		private fun TimedLocation.isNear(location: LocationFixPayload): Boolean =
			distanceTo(location) <= CORROBORATION_MAX_DRIFT_METERS
	}

	private data class StationaryLocationRun(
		val anchor: TimedLocation,
		var latestMaxAge: Long,
		var latestAt: Long = anchor.atNanos,
		var fixCount: Int = 1,
	) {
		fun canConfirm(now: Long): Boolean = fixCount >= CORROBORATION_MIN_FIXES &&
			latestAt - anchor.atNanos >= CORROBORATION_DWELL_NANOS &&
			now - latestAt <= latestMaxAge
	}

	private data class TimedLocation(val payload: LocationFixPayload, val atNanos: Long) {
		fun isMeaningfulDisplacement(next: LocationFixPayload, nextAtNanos: Long): Boolean {
			if (nextAtNanos - atNanos !in 1..LOCATION_DISPLACEMENT_WINDOW_NANOS) {
				return false
			}
			val beforeAccuracy = payload.horizontalAccuracyMeters ?: return false
			val nextAccuracy = next.horizontalAccuracyMeters ?: return false
			val uncertainty = beforeAccuracy + nextAccuracy
			return distanceTo(next) >= max(MINIMUM_DISPLACEMENT_METERS, uncertainty.toDouble())
		}

		fun distanceTo(next: LocationFixPayload): Double = haversineMeters(
			payload.latitudeDegrees,
			payload.longitudeDegrees,
			next.latitudeDegrees,
			next.longitudeDegrees,
		)
	}

	private companion object {
		const val ACTIVITY_STILL = StableActivityTypeCode.STILL
		const val ACTIVITY_WALKING = StableActivityTypeCode.WALKING
		const val ACTIVITY_RUNNING = StableActivityTypeCode.RUNNING
		const val ACTIVITY_ON_BICYCLE = StableActivityTypeCode.ON_BICYCLE
		const val ACTIVITY_IN_VEHICLE = StableActivityTypeCode.IN_VEHICLE
		const val ACTIVITY_ON_FOOT = StableActivityTypeCode.ON_FOOT
		val MOVING_ACTIVITY_TYPES = setOf(
			ACTIVITY_IN_VEHICLE, ACTIVITY_ON_BICYCLE, ACTIVITY_RUNNING, ACTIVITY_ON_FOOT, ACTIVITY_WALKING,
		)
		const val TRANSITION_ENTER = 0
		const val TRANSITION_EXIT = 1
		const val MIN_ACTIVITY_CONFIDENCE = 55
		const val STRONG_STILL_CONFIDENCE = 75
		const val CORROBORATING_STILL_CONFIDENCE = 85
		const val REQUIRED_STATIONARY_CONFIRMATIONS = 2
		const val MAX_MOTION_LOCATION_ACCURACY_METERS = 75f
		const val VEHICLE_SPEED_METERS_PER_SECOND = 5f
		const val MOVING_SPEED_METERS_PER_SECOND = 0.8f
		const val STATIONARY_SPEED_METERS_PER_SECOND = 0.2f
		const val MINIMUM_DISPLACEMENT_METERS = 25.0
		const val NANOS_PER_SECOND = 1_000_000_000L
		const val STATIONARY_CONFIRMATION_SPACING_NANOS = 20 * NANOS_PER_SECOND
		const val STATIONARY_DWELL_NANOS = 90 * NANOS_PER_SECOND
		const val CORROBORATION_MIN_FIXES = 3
		const val CORROBORATION_DWELL_NANOS = 30 * NANOS_PER_SECOND
		const val CORROBORATION_MAX_FIX_GAP_NANOS = 35 * NANOS_PER_SECOND
		const val CORROBORATION_MAX_DELIVERY_AGE_NANOS = 5 * NANOS_PER_SECOND
		const val CORROBORATION_MAX_BATCHED_DELIVERY_AGE_NANOS = 3 * NANOS_PER_SECOND
		const val CORROBORATION_MAX_STILL_AGE_NANOS = 45 * NANOS_PER_SECOND
		const val CORROBORATION_MAX_ACCURACY_METERS = 10f
		const val CORROBORATION_MAX_SPEED_METERS_PER_SECOND = 0.15f
		const val CORROBORATION_MAX_DRIFT_METERS = 6.0
		const val MOTION_HINT_MAX_AGE_NANOS = 30 * NANOS_PER_SECOND
		const val STILL_HINT_MAX_AGE_NANOS = 120 * NANOS_PER_SECOND
		const val GENERAL_MOTION_HOLD_NANOS = 90 * NANOS_PER_SECOND
		const val PEDESTRIAN_HOLD_NANOS = 120 * NANOS_PER_SECOND
		const val VEHICLE_EXIT_HOLD_NANOS = 90 * NANOS_PER_SECOND
		const val VEHICLE_CONTINUITY_NANOS = 10 * 60 * NANOS_PER_SECOND
		const val LOCATION_DISPLACEMENT_WINDOW_NANOS = 2 * 60 * NANOS_PER_SECOND
	}
}

internal fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
	val earthRadiusMeters = 6_371_000.0
	val latitudeDelta = Math.toRadians(lat2 - lat1)
	val longitudeDelta = Math.toRadians(lon2 - lon1)
	val a = sin(latitudeDelta / 2).let { it * it } +
		cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
		sin(longitudeDelta / 2).let { it * it }
	return earthRadiusMeters * 2 * asin(sqrt(a.coerceIn(0.0, 1.0)))
}
