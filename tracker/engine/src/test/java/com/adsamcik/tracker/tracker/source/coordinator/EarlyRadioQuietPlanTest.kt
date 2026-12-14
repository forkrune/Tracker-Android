package com.adsamcik.tracker.tracker.source.coordinator

import com.adsamcik.tracker.shared.preferences.tracking.TrackingParamsState
import com.adsamcik.tracker.tracker.source.control.CollectionMotionPolicy
import com.adsamcik.tracker.tracker.source.control.acquisitionProfile
import com.adsamcik.tracker.tracker.source.model.CellMode
import com.adsamcik.tracker.tracker.source.model.CellPlan
import com.adsamcik.tracker.tracker.source.model.LocationBackend
import com.adsamcik.tracker.tracker.source.model.SourceKind
import com.adsamcik.tracker.tracker.source.model.WifiMode
import com.adsamcik.tracker.tracker.source.model.WifiPlan
import io.kotest.matchers.shouldBe
import org.junit.Assert.assertNotEquals
import org.junit.Test

class EarlyRadioQuietPlanTest {
	private val subject = SourcePlanResolver()
	private val settings = TrackingParamsState(
		balanceProfileVersion = 1, overallBalanceLevel = 4, locationProfileVersion = 1,
		locationBalanceLevel = 4, locationEnabled = true, activityEnabled = true, stepsEnabled = true,
		wifiEnabled = true, cellEnabled = true, barometerEnabled = true,
	)
	private val environment = SourcePlanEnvironment(LocationBackend.FUSED, true, setOf(1), setOf(SourceKind.LOCATION))
	private val moving = CollectionMotionPolicy.unrestricted().acquisitionProfile.copy(moving = true)
	private val context = PlanResolutionContext(emptyMap(), false, false, false,
		motionProfile = moving, locationProfileLevel = 4, locationLiveFocus = true)
	private val inputs = SourceSessionPlanInputs(settings, environment, context, emptyList(), "boot", "UTC")

	@Test
	fun `early radio quiet pauses active polls without changing motion sensors or protected radios`() {
		val desired = SemanticAcquisitionPlanFactory().create(settings, 1, 0, environment)
		val quietContext = context.copy(motionProfile = moving.copy(quietRadios = true))
		val quiet = subject.resolve(desired, emptyList(), quietContext).applicablePlans
		listOf(SourceKind.LOCATION, SourceKind.ACTIVITY, SourceKind.STEPS, SourceKind.PRESSURE).forEach { source ->
			quiet.getValue(source) shouldBe desired.plans.getValue(source)
		}
		(quiet.getValue(SourceKind.WIFI) as WifiPlan).mode shouldBe WifiMode.BROADCAST_DRIVEN
		(quiet.getValue(SourceKind.CELL) as CellPlan).mode shouldBe CellMode.OBSERVE_CHANGES
		subject.resolve(desired, emptyList(), context).applicablePlans shouldBe desired.plans

		val wifi = desired.plans.getValue(SourceKind.WIFI)
		val wifiDemand = inputs.captureDemand(SourceKind.WIFI).copy(adaptiveReductionAllowed = false)
		val protected = subject.resolve(desired, listOf(wifiDemand), quietContext).applicablePlans
		protected.getValue(SourceKind.WIFI) shouldBe wifi
		(protected.getValue(SourceKind.CELL) as CellPlan).mode shouldBe CellMode.OBSERVE_CHANGES
	}

	@Test
	fun `early radio quiet changes plan identity only for active optional radios`() {
		assertNotEquals(fingerprint(inputs), fingerprint(inputs, quiet = true))
		val inactive = inputs.copy(settings = settings.copy(overallBalanceLevel = 3, locationBalanceLevel = 3))
		fingerprint(inactive, quiet = true) shouldBe fingerprint(inactive)
		val disabled = inputs.copy(settings = settings.copy(wifiEnabled = false, cellEnabled = false))
		fingerprint(disabled, quiet = true) shouldBe fingerprint(disabled)
		val batterySaver = inputs.copy(resolutionContext = context.copy(powerSaver = true))
		fingerprint(batterySaver, quiet = true) shouldBe fingerprint(batterySaver)
		val protected = inputs.copy(demands = listOf(
			inputs.captureDemand(SourceKind.WIFI).copy(adaptiveReductionAllowed = false),
			inputs.captureDemand(SourceKind.CELL).copy(adaptiveReductionAllowed = false),
		))
		fingerprint(protected, quiet = true) shouldBe fingerprint(protected)
	}

	private fun fingerprint(inputs: SourceSessionPlanInputs, quiet: Boolean = false): String = inputs.copy(
		resolutionContext = inputs.resolutionContext.copy(motionProfile = moving.copy(quietRadios = quiet)),
	).planInputsFingerprint(
		rolloutRevision = 1L,
		captureMode = CaptureReachabilityMode.MANUAL_SESSION_CAPTURE,
		startOrigin = SessionStartOrigin.MANUAL_FOREGROUND_START,
		foregroundCapabilityFlags = 1L,
		controlDependencies = emptySet(),
	)
}
