package com.adsamcik.tracker.tracker.source.coordinator

import com.adsamcik.tracker.shared.preferences.tracking.LocationBackgroundMode
import com.adsamcik.tracker.shared.preferences.tracking.TrackingParamsState
import com.adsamcik.tracker.tracker.source.model.DemandReason
import com.adsamcik.tracker.tracker.source.model.EvidenceQuality
import com.adsamcik.tracker.tracker.source.model.LocationAcquisitionFloor
import com.adsamcik.tracker.tracker.source.model.LocationBackend
import com.adsamcik.tracker.tracker.source.model.LocationFloorMode
import com.adsamcik.tracker.tracker.source.model.SourceDemand
import com.adsamcik.tracker.tracker.source.model.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AdaptiveLocationPlanFingerprintTest {
    @Test
    fun `overall overrides and actual participant set fence adopted delayed starts`() {
        val settings = TrackingParamsState(balanceProfileVersion = 1, overallBalanceLevel = 2,
            locationProfileVersion = 1, locationBalanceLevel = 2)
        val initial = inputs(settings)
        val original = fingerprint(initial)
        assertNotEquals(original, fingerprint(inputs(settings.copy(overallBalanceLevel = 3, locationBalanceLevel = 3))))
        assertNotEquals(original, fingerprint(inputs(settings.copy(sourceBalanceOverrides =
            com.adsamcik.tracker.shared.preferences.tracking.SourceBalanceOverrides(wifi = 5)))))
        assertNotEquals(original, fingerprint(initial.copy(environment = initial.environment.copy(liveSources = setOf(SourceKind.STEPS)))))
        assertEquals(original, fingerprint(inputs(settings.copy())))
    }

	@Test
	fun `legacy prepared inputs retain their persisted digest`() {
		assertEquals(
			"6a41931c30ef54b982ae3c10016ac856b0b9ea91ad37abba12299aae9511e738",
			fingerprint(inputs(TrackingParamsState())),
		)
	}

	@Test
	fun `new metadata does not alter a legacy prepared start`() {
		val legacy = inputs(TrackingParamsState())
		assertEquals(fingerprint(legacy), fingerprint(legacy.copy(
			environment = legacy.environment.copy(liveSources = setOf(SourceKind.LOCATION)),
			resolutionContext = legacy.resolutionContext.copy(locationLiveFocus = true),
		)))
	}

	@Test
	fun `balance background consent mode and assistance fence delayed adaptive starts`() {
		val settings = TrackingParamsState(locationProfileVersion = 1, locationBalanceLevel = 3,
			locationBackgroundMode = LocationBackgroundMode.ADAPTIVE)
		val original = fingerprint(inputs(settings))
		listOf(
			settings.copy(locationBalanceLevel = 4),
			settings.copy(locationBackgroundMode = LocationBackgroundMode.PASSIVE_ONLY),
			settings.copy(locationMotionAssistanceEnabled = true),
		).forEach { changed -> assertNotEquals(original, fingerprint(inputs(changed))) }
	}

	@Test
	fun `live participation and stationary profile are part of adaptive identity`() {
		val initial = inputs(TrackingParamsState(locationProfileVersion = 1, locationBalanceLevel = 3))
		assertNotEquals(fingerprint(initial), fingerprint(initial.copy(
			environment = initial.environment.copy(liveSources = setOf(SourceKind.LOCATION)),
			resolutionContext = initial.resolutionContext.copy(locationLiveFocus = true),
		)))
		assertNotEquals(fingerprint(initial), fingerprint(initial.copy(
			resolutionContext = initial.resolutionContext.copy(locationProfileLevel = 4),
		)))
		assertNotEquals(fingerprint(initial), fingerprint(initial.copy(
			resolutionContext = initial.resolutionContext.copy(
				batteryPressure = com.adsamcik.tracker.tracker.policy.BatteryPressure.STRONG),
		)))
	}

	@Test
	fun `slow motion changes input identity only when it can lengthen Fused batching`() {
		val initial = inputs(TrackingParamsState(locationProfileVersion = 1, locationBalanceLevel = 4))
		val fused = initial.copy(
			environment = initial.environment.copy(
				locationBackend = LocationBackend.FUSED, liveSources = setOf(SourceKind.LOCATION),
			),
			resolutionContext = initial.resolutionContext.copy(locationLiveFocus = true),
		)
		fun slow(input: SourceSessionPlanInputs) = input.copy(
			resolutionContext = input.resolutionContext.copy(
				motionProfile = input.resolutionContext.motionProfile.copy(slowStraightLocation = true),
			),
		)
		assertNotEquals(fingerprint(fused), fingerprint(slow(fused)))
		val tightDemand = SourceDemand(
			source = SourceKind.LOCATION, maximumAgeMs = 120_000L, desiredLatencyMs = 5_000L,
			quality = EvidenceQuality.HIGH, reason = DemandReason.LIVE_UI,
			acquisitionFloor = LocationAcquisitionFloor(LocationFloorMode.HIGH_ACCURACY),
			requestedDeliveryLatencyMs = 10_000L, adaptiveReductionAllowed = true,
		)
		val unavailable = fused.resolutionContext.copy(
			constraints = mapOf(SourceKind.LOCATION to SourceConstraint(providerAvailable = false)),
		)
		listOf(
			fused.copy(environment = fused.environment.copy(locationBackend = LocationBackend.FRAMEWORK)),
			fused.copy(environment = fused.environment.copy(preciseLocationAvailable = false)),
			fused.copy(resolutionContext = unavailable),
			fused.copy(demands = listOf(tightDemand)),
			fused.copy(demands = listOf(tightDemand.copy(maximumAgeMs = 30_000L, requestedDeliveryLatencyMs = null))),
		).forEach { ineligible -> assertEquals(fingerprint(ineligible), fingerprint(slow(ineligible))) }
	}

	private fun inputs(settings: TrackingParamsState) = SourceSessionPlanInputs(
		settings = settings,
		environment = SourcePlanEnvironment(LocationBackend.FRAMEWORK, true, emptySet()),
		resolutionContext = PlanResolutionContext(
			constraints = emptyMap(), powerSaver = false, doze = false, severeThermalPressure = false,
			locationProfileLevel = settings.locationBalanceLevel,
		),
		demands = emptyList(),
		clockDomainId = "boot-1",
		zoneId = "UTC",
	)

	private fun fingerprint(inputs: SourceSessionPlanInputs) = inputs.planInputsFingerprint(
		rolloutRevision = 1L,
		captureMode = CaptureReachabilityMode.MANUAL_SESSION_CAPTURE,
		startOrigin = SessionStartOrigin.MANUAL_FOREGROUND_START,
		foregroundCapabilityFlags = 1L,
		controlDependencies = emptySet(),
	)
}
