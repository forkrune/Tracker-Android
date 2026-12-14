package com.adsamcik.tracker.tracker.source.control

import com.adsamcik.tracker.tracker.source.model.ActivityRecognitionPayload
import com.adsamcik.tracker.tracker.source.model.ActivityTransitionPayload
import com.adsamcik.tracker.tracker.source.model.LocationFixPayload
import com.adsamcik.tracker.tracker.source.model.LogicalTrackingId
import com.adsamcik.tracker.tracker.source.model.PlanAttribution
import com.adsamcik.tracker.tracker.source.model.ServiceRunId
import com.adsamcik.tracker.tracker.source.model.SourceEvidenceCandidate
import com.adsamcik.tracker.tracker.source.model.SourceInstanceId
import com.adsamcik.tracker.tracker.source.model.SourcePayload
import com.adsamcik.tracker.tracker.source.model.SourceQuality
import com.adsamcik.tracker.tracker.source.model.SourceQualityFlag
import com.adsamcik.tracker.tracker.source.model.StableActivityTypeCode
import com.adsamcik.tracker.tracker.source.model.StepCounterWindowPayload
import io.kotest.matchers.shouldBe
import org.junit.Test

class CollectionMotionCorroboratedStopTest {
	private val subject = CollectionMotionController()

	@Test
	fun `early radio quiet keeps full motion sensing and ends as soon as GPS detects movement`() {
		startMoving()
		admit(gps(1), still(5), gps(16))
		subject.tick(seconds(30))
		expectFullFidelity(CollectionMotionState.MOVING)

		admit(gps(31))
		expectFullFidelity(CollectionMotionState.MOVING, quietRadios = true)
		subject.policy.value.lowLatencyStepReporting shouldBe true
		subject.policy.value.continuousPressureAllowed shouldBe true

		admit(gps(32).let { it.copy(payload = it.payload.copy(speedMetersPerSecond = 1.2f)) })
		expectFullFidelity(CollectionMotionState.MOVING)
	}

	@Test
	fun `authorized transient STILL entry also corroborates and a later STILL exit resumes radio polls`() {
		subject.configureScope(RUN, BOOT, 0L)
		admit(gps(1))
		subject.onMotionAssistance(RUN, BOOT, seconds(5), seconds(5), STILL, TRANSITION_ENTER)
		admit(gps(16), gps(31))
		expectFullFidelity(CollectionMotionState.UNKNOWN, quietRadios = true)

		admit(evidence(ActivityTransitionPayload(STILL, TRANSITION_EXIT, seconds(32)), 32))
		subject.onMotionAssistance(RUN, BOOT, seconds(6), seconds(32), STILL, TRANSITION_ENTER)
		expectFullFidelity(CollectionMotionState.UNKNOWN)
	}

	@Test
	fun `GPS alone or weak STILL keeps the 90 second fallback`() {
		listOf(emptyList(), listOf(still(5, confidence = 80))).forEach { activity ->
			startMoving()
			admit(gps(1))
			activity.forEach(subject::onDurableEvidence)
			admit(gps(16), gps(31))
			subject.tick(seconds(90))
			expectFullFidelity(CollectionMotionState.MOVING)
			subject.tick(seconds(91))
			subject.policy.value.motionState shouldBe CollectionMotionState.STATIONARY
		}
	}

	@Test
	fun `unreliable or delayed GPS cannot contribute to an early stop`() {
		val middle = gps(16)
		val unusable = listOf(
			middle.copy(locationSpeedAccuracyMetersPerSecond = null),
			middle.copy(locationSpeedAccuracyMetersPerSecond = 0.13f),
			middle.copy(payload = middle.payload.copy(horizontalAccuracyMeters = 35f)),
			middle.copy(payload = middle.payload.copy(isMock = true)),
			middle.copy(quality = SourceQuality(flags = setOf(SourceQualityFlag.APPROXIMATE))),
			middle.copy(quality = SourceQuality(flags = setOf(SourceQualityFlag.BATCHED, SourceQualityFlag.CACHED))),
			middle.copy(receivedElapsedRealtimeNanos = seconds(22)),
		)
		unusable.forEach { fix ->
			startMoving()
			admit(gps(1), still(5), fix, gps(31))
			expectFullFidelity(CollectionMotionState.MOVING)
		}
	}

	@Test
	fun `short GPS silence and steady position drift cannot complete the dwell`() {
		startMoving()
		admit(gps(1), still(5), gps(16))
		subject.tick(seconds(31))
		expectFullFidelity(CollectionMotionState.MOVING)
		admit(still(40), gps(52))
		expectFullFidelity(CollectionMotionState.MOVING)

		startMoving()
		admit(gps(1), still(5), gps(16, northDegrees = 0.00004), gps(31, northDegrees = 0.00008))
		expectFullFidelity(CollectionMotionState.MOVING)
	}

	@Test
	fun `clock domain observation order and distinct observation times guard early stop evidence`() {
		subject.configureScope(RUN, BOOT, 0L)
		admit(gps(1), still(5), gps(31).copy(clockDomainId = "retired-boot"), gps(36))
		admit(gps(35).copy(receivedElapsedRealtimeNanos = seconds(36)), gps(36))
		expectFullFidelity(CollectionMotionState.UNKNOWN)
		admit(gps(39))
		expectFullFidelity(CollectionMotionState.UNKNOWN, quietRadios = true)
	}

	@Test
	fun `delayed or expired Activity cannot corroborate current GPS`() {
		startMoving()
		admit(gps(1), still(5).copy(receivedElapsedRealtimeNanos = seconds(11)), gps(16), gps(31))
		expectFullFidelity(CollectionMotionState.MOVING)

		startMoving()
		admit(still(1), gps(18), gps(34), gps(50))
		expectFullFidelity(CollectionMotionState.MOVING)
	}

	@Test
	fun `same time walking evidence takes precedence over STILL`() {
		startMoving()
		admit(gps(1), gps(16), gps(31), still(31))
		expectFullFidelity(CollectionMotionState.MOVING)
		admit(activity(31, StableActivityTypeCode.WALKING, 90))
		expectFullFidelity(CollectionMotionState.PEDESTRIAN)
		admit(gps(32), still(35), gps(47), gps(62))
		expectFullFidelity(CollectionMotionState.PEDESTRIAN, quietRadios = true)
	}

	@Test
	fun `early radio quiet needs fresh GPS and ordinary stillness still uses the original dwell`() {
		startMoving()
		admit(gps(1), still(5), gps(16), gps(31))
		subject.tick(seconds(66))
		expectFullFidelity(CollectionMotionState.MOVING, quietRadios = true)
		subject.tick(seconds(67))
		expectFullFidelity(CollectionMotionState.MOVING)
		subject.tick(seconds(91))
		subject.policy.value.motionState shouldBe CollectionMotionState.STATIONARY
		subject.policy.value.locationStrategy shouldBe LocationCollectionStrategy.LOW_POWER_SENTINEL
	}

	@Test
	fun `recent walking and hardware steps retain pedestrian priority`() {
		val pedestrianEvidence = listOf(activity(8, StableActivityTypeCode.WALKING, 90), steps(8))
		pedestrianEvidence.forEach { movement ->
			startMoving()
			admit(gps(1), still(5), movement, gps(9), still(10), gps(24), gps(39))
			expectFullFidelity(CollectionMotionState.PEDESTRIAN, quietRadios = true)
			subject.tick(seconds(128))
			expectFullFidelity(CollectionMotionState.PEDESTRIAN)
		}
	}

	@Test
	fun `fresh fixes at the ends of batches quiet radios during a walking stop until steps resume`() {
		startMoving()
		admit(activity(8, StableActivityTypeCode.WALKING, 90), batchedGps(9, receivedAt = 11), still(11))
		admit(batchedGps(14, receivedAt = 26), batchedGps(24, receivedAt = 26))
		expectFullFidelity(CollectionMotionState.PEDESTRIAN)

		admit(batchedGps(29, receivedAt = 42), batchedGps(39, receivedAt = 42))
		expectFullFidelity(CollectionMotionState.PEDESTRIAN, quietRadios = true)
		subject.policy.value.lowLatencyStepReporting shouldBe true
		subject.policy.value.continuousPressureAllowed shouldBe true

		admit(steps(43))
		expectFullFidelity(CollectionMotionState.PEDESTRIAN)
	}

	@Test
	fun `older batched fixes cannot fill the stillness run even when their positions are stable`() {
		startMoving()
		admit(gps(1), still(5), batchedGps(16, receivedAt = 20), batchedGps(31, receivedAt = 35))
		expectFullFidelity(CollectionMotionState.MOVING)
		admit(batchedGps(39, receivedAt = 42))
		expectFullFidelity(CollectionMotionState.MOVING)
	}

	@Test
	fun `late Activity cannot corroborate a batched fix that has since aged out`() {
		startMoving()
		admit(gps(1), gps(16), batchedGps(31, receivedAt = 31))
		admit(still(30).copy(receivedElapsedRealtimeNanos = seconds(35)))
		expectFullFidelity(CollectionMotionState.MOVING)
	}

	@Test
	fun `fresh stop evidence retains vehicle continuity with or without a vehicle exit`() {
		listOf(false, true).forEach { vehicleExit ->
			startMoving()
			admit(activity(5, StableActivityTypeCode.IN_VEHICLE, 90), gps(6), still(7), gps(21))
			if (vehicleExit) {
				val exit = ActivityTransitionPayload(StableActivityTypeCode.IN_VEHICLE, TRANSITION_EXIT, seconds(25))
				admit(evidence(exit, 25))
			}
			admit(gps(36))
			expectFullFidelity(CollectionMotionState.VEHICLE)
			val heldUntil = if (vehicleExit) {
				95L
			} else {
				605L
			}
			subject.tick(seconds(heldUntil))
			expectFullFidelity(CollectionMotionState.VEHICLE)
		}
	}

	private fun startMoving() = subject.startSession(LOGICAL, RUN, 0L, initialMotion = true)

	private fun expectFullFidelity(state: CollectionMotionState, quietRadios: Boolean = false) {
		subject.policy.value.motionState shouldBe state
		subject.policy.value.locationStrategy shouldBe LocationCollectionStrategy.FULL_FIDELITY
		subject.policy.value.quietRadios shouldBe quietRadios
	}

	private fun admit(vararg evidence: SourceEvidenceCandidate<*>) = evidence.forEach(subject::onDurableEvidence)

	private fun gps(at: Long, northDegrees: Double = 0.0): SourceEvidenceCandidate<LocationFixPayload> =
		evidence(LocationFixPayload(50.0 + northDegrees, 14.0, 5f, null, null, 0.05f, null, "gps", isMock = false), at)
			.copy(locationSpeedAccuracyMetersPerSecond = 0.05f)

	private fun batchedGps(at: Long, receivedAt: Long) = gps(at).copy(
		receivedElapsedRealtimeNanos = seconds(receivedAt),
		quality = SourceQuality(flags = setOf(SourceQualityFlag.BATCHED)),
	)

	private fun still(at: Long, confidence: Int = 95) = activity(at, STILL, confidence)

	private fun activity(at: Long, type: Int, confidence: Int) =
		evidence(ActivityRecognitionPayload(type, confidence, seconds(at)), at)

	private fun steps(at: Long) = evidence(
		StepCounterWindowPayload(
			bootClockDomainId = BOOT,
			firstCumulativeCount = 100L,
			lastCumulativeCount = 102L,
			deltaCount = 2L,
			windowStartElapsedRealtimeNanos = seconds(at - 1L),
			windowEndElapsedRealtimeNanos = seconds(at),
			firstProviderSequence = 1L,
			lastProviderSequence = 2L,
			baselineReset = false,
		),
		at,
	)

	private fun <T : SourcePayload> evidence(payload: T, at: Long) = SourceEvidenceCandidate(
		providerDedupKey = null,
		logicalTrackingId = LogicalTrackingId(LOGICAL),
		serviceRunId = ServiceRunId(RUN),
		source = payload.source,
		sourceInstanceId = SourceInstanceId("${payload.source.name.lowercase()}-instance"),
		registrationGeneration = 1,
		sourceSequence = at,
		configRevision = 1,
		planAttribution = PlanAttribution.CAPTURED_REGISTRATION,
		clockDomainId = BOOT,
		observedElapsedRealtimeNanos = seconds(at),
		receivedElapsedRealtimeNanos = seconds(at),
		wallTimeMs = at * 1_000L,
		wallTimeUncertaintyMs = 0,
		capturedCollectedDataEpoch = 0,
		acquiredAtMs = at * 1_000L,
		quality = SourceQuality(),
		payloadVersion = 1,
		payload = payload,
	)

	private fun seconds(value: Long) = value * 1_000_000_000L

	private companion object {
		const val LOGICAL = "logical"
		const val RUN = "run"
		const val BOOT = "boot"
		const val STILL = StableActivityTypeCode.STILL
		const val TRANSITION_ENTER = 0
		const val TRANSITION_EXIT = 1
	}
}
