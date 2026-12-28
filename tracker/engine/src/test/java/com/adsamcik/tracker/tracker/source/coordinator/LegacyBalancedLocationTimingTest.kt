package com.adsamcik.tracker.tracker.source.coordinator

import com.adsamcik.tracker.shared.preferences.tracking.SourceCollectionFrequency
import com.adsamcik.tracker.shared.preferences.tracking.TrackingParamsState
import com.adsamcik.tracker.tracker.source.battery.QualitativeBatteryImpactEstimator
import com.adsamcik.tracker.tracker.source.control.CollectionMotionPolicy
import com.adsamcik.tracker.tracker.source.control.LocationCollectionStrategy
import com.adsamcik.tracker.tracker.source.control.acquisitionProfile
import com.adsamcik.tracker.tracker.source.model.AcquisitionPlanRevision
import com.adsamcik.tracker.tracker.source.model.LocationBackend
import com.adsamcik.tracker.tracker.source.model.LocationMode
import com.adsamcik.tracker.tracker.source.model.LocationPlan
import com.adsamcik.tracker.tracker.source.model.SourceDegradedReason
import com.adsamcik.tracker.tracker.source.model.SourceDemand
import com.adsamcik.tracker.tracker.source.model.SourceKind
import com.adsamcik.tracker.tracker.source.model.satisfies
import io.kotest.matchers.shouldBe
import org.junit.Test

/** Test sources only until the tracking-infrastructure convergence batch. */
class LegacyBalancedLocationTimingTest {
	private val factory = SemanticAcquisitionPlanFactory()
	private val resolver = SourcePlanResolver()
	private val location = SourceKind.LOCATION
	private val context = PlanResolutionContext(emptyMap(), false, false, false)
	private val environment = SourcePlanEnvironment(LocationBackend.FUSED, true, emptySet(), setOf(location))

	private fun inputs(settings: TrackingParamsState, env: SourcePlanEnvironment = environment) =
		SourceSessionPlanInputs(settings, env, context, emptyList(), "boot-1", "UTC")

	@Test
	fun `all authoritative slider choices satisfy the actual capture contract without changing sampling`() {
		for (backend in LocationBackend.entries) {
			for (time in 0..60 step 5) {
				checkSpatialChoices(backend, time.coerceAtLeast(1))
			}
		}
	}

	private fun checkSpatialChoices(backend: LocationBackend, seconds: Int) {
		for (distance in 0..200 step 10) {
			for (accuracy in 10..200 step 10) {
				val settings = TrackingParamsState(
					minTimeSeconds = seconds,
					minDistanceMeters = distance.coerceAtLeast(1),
					requiredAccuracyMeters = accuracy,
				)
				checkChoice(backend, settings)
			}
		}
	}

	private fun checkChoice(backend: LocationBackend, settings: TrackingParamsState) {
		val env = environment.copy(locationBackend = backend)
		val demand = inputs(settings, env).captureDemand(location)
		val desired = factory.create(settings, 1, 0, env)
		val plan = desired.plans.getValue(location) as LocationPlan
		val interval = settings.minTimeSeconds * 1_000L
		plan shouldBe LocationPlan(
			1, backend, LocationMode.BALANCED, interval, interval, settings.minDistanceMeters.toFloat(),
			(interval * 5).coerceIn(10_000L, 120_000L), preciseLocationAvailable = true,
		)
		plan.satisfies(demand) shouldBe true
		val resolved = resolver.resolve(desired, listOf(demand), context)
		resolved.degradedReasons.getValue(location) shouldBe emptySet()
		resolved.applicablePlans.getValue(location) shouldBe plan
	}

	@Test
	fun `off grid values stay exact and impossible intervals report a floor conflict even in preview`() {
		val preview = DefaultTrackingSettingsStatusProvider(
			factory, resolver, QualitativeBatteryImpactEstimator(), TrackingCoordinatorTelemetry(),
		)
		val env = environment.copy(preciseLocationAvailable = false, liveSources = emptySet())
		for (seconds in listOf(-1, 0, 1, 2, 17, 23, 24, 25, 61, 119, 120, 121, Int.MAX_VALUE)) {
			val settings = TrackingParamsState(minTimeSeconds = seconds, minDistanceMeters = 43)
			val feasible = seconds in 1..120
			val demand = inputs(settings, env).captureDemand(location)
			val desired = factory.create(settings, 1, 0, env)
			val plan = desired.plans.getValue(location) as LocationPlan
			plan.requestedIntervalMs shouldBe seconds * 1_000L
			plan.minimumDisplacementMeters shouldBe 43f
			plan.preciseLocationAvailable shouldBe false
			val resolved = resolver.resolve(desired, listOf(demand), context)
			resolved.applicablePlans.getValue(location).enabled shouldBe feasible
			resolved.applicablePlans.getValue(SourceKind.STEPS).enabled shouldBe true
			val reason = SourceDegradedReason.DEMAND_FLOOR_UNSATISFIED
			resolved.degradedReasons.getValue(location).contains(reason) shouldBe !feasible
			val status = preview.preview(settings, TrackingSettingsPreviewEnvironment(env, context))
			status.sources.getValue(location).reasonCodes.contains(reason.name) shouldBe !feasible
		}
	}

	@Test
	fun `stationary reductions keep the direct floor and movement restores the exact target`() {
		val stationary = CollectionMotionPolicy.unrestricted().acquisitionProfile.copy(
			stationary = true,
			moving = false,
			locationStrategy = LocationCollectionStrategy.PASSIVE_WHILE_STATIONARY,
		)
		for (activity in listOf(true, false)) {
			val settings = TrackingParamsState(minTimeSeconds = 25, activityEnabled = activity)
			val desired = factory.create(settings, 1, 0, environment)
			val demand = inputs(settings).captureDemand(location)
			val quiet = resolver.resolve(desired, listOf(demand), context.copy(motionProfile = stationary))
			val sentinel = quiet.applicablePlans.getValue(location) as LocationPlan
			sentinel.mode shouldBe LocationMode.LOW_POWER
			sentinel.requestedIntervalMs shouldBe if (activity) {
				60_000L
			} else {
				30_000L
			}
			sentinel.maximumBatchDelayMs shouldBe 120_000L
			sentinel.satisfies(demand) shouldBe true
			val moving = resolver.resolve(desired, listOf(demand), context)
			moving.applicablePlans.getValue(location) shouldBe desired.plans.getValue(location)
		}
	}

	@Test
	fun `stricter demands and missing permission cannot force stronger or unauthorized capture`() {
		val settings = TrackingParamsState(minTimeSeconds = 60)
		val desired = factory.create(settings, 1, 0, environment)
		val demand = inputs(settings).captureDemand(location)
		val target = desired.plans.getValue(location) as LocationPlan
		for (extra in listOf(demand.copy(maximumAgeMs = 119_999L), demand.copy(requestedDeliveryLatencyMs = 119_999L))) {
			val conflict = resolver.resolve(desired, listOf(demand, extra), context)
			conflict.applicablePlans.getValue(location).enabled shouldBe false
			conflict.applicablePlans.getValue(location) shouldBe target.copy(mode = LocationMode.DISABLED)
			conflict.degradedReasons.getValue(location) shouldBe setOf(SourceDegradedReason.DEMAND_FLOOR_UNSATISFIED)
		}
		checkPermissionLoss(desired, demand)
	}

	@Test
	fun `adaptive capture still requires permission when dormant legacy timing is impossible`() {
		val env = environment.copy(liveSources = emptySet())
		for (level in 1..5) {
			val adopted = TrackingParamsState(
				minTimeSeconds = 121, locationProfileVersion = 1, locationBalanceLevel = level,
			)
			val global = adopted.copy(balanceProfileVersion = 1, overallBalanceLevel = level)
			for (settings in listOf(adopted, global)) {
				val desired = factory.create(settings, 1, 0, env)
				checkPermissionLoss(desired, inputs(settings, env).captureDemand(location))
			}
		}
	}

	private fun checkPermissionLoss(desired: AcquisitionPlanRevision, demand: SourceDemand) {
		val target = desired.plans.getValue(location) as LocationPlan
		target.satisfies(demand) shouldBe true
		val denied = context.copy(constraints = mapOf(location to SourceConstraint(permissionGranted = false)))
		val blocked = resolver.resolve(desired, listOf(demand), denied)
		blocked.applicablePlans.getValue(location).enabled shouldBe false
		blocked.applicablePlans.getValue(location) shouldBe target.copy(mode = LocationMode.DISABLED)
		blocked.applicablePlans.getValue(location).satisfies(demand) shouldBe false
		blocked.applicablePlans.getValue(SourceKind.STEPS) shouldBe desired.plans.getValue(SourceKind.STEPS)
		blocked.degradedReasons.getValue(location) shouldBe setOf(
			SourceDegradedReason.PERMISSION_MISSING,
			SourceDegradedReason.DEMAND_FLOOR_UNSATISFIED,
		)
		// A preview without a direct consumer has no outstanding capture floor to report.
		val preview = resolver.resolve(desired, emptyList(), denied)
		preview.applicablePlans.getValue(location) shouldBe target.copy(mode = LocationMode.DISABLED)
		preview.degradedReasons.getValue(location) shouldBe setOf(SourceDegradedReason.PERMISSION_MISSING)
	}

	@Test
	fun `historical overlong bytes round trip but never qualify as a fresh capture plan`() {
		val settings = TrackingParamsState(minTimeSeconds = 25)
		val desired = factory.create(settings, 1, 0, environment)
		val old = (desired.plans.getValue(location) as LocationPlan).copy(maximumBatchDelayMs = 125_000L)
		val codec = SourcePlanCodec()
		val encoded = codec.encode(old)
		encoded.formatVersion shouldBe 1
		codec.decode(encoded.bytes) shouldBe old
		val historical = desired.copy(plans = mapOf(location to old))
		val resolved = resolver.resolve(historical, listOf(inputs(settings).captureDemand(location)), context)
		resolved.applicablePlans.getValue(location).enabled shouldBe false
		resolved.degradedReasons.getValue(location) shouldBe setOf(SourceDegradedReason.DEMAND_FLOOR_UNSATISFIED)
	}

	@Test
	fun `other QoS and adopted profiles ignore dormant impossible legacy time`() {
		val saved = TrackingParamsState(minTimeSeconds = 121)
		fun target(state: TrackingParamsState) =
			factory.create(state, 1, 0, environment).plans.getValue(location) as LocationPlan
		for (qos in SourceCollectionFrequency.entries.filterNot { it == SourceCollectionFrequency.BALANCED }) {
			val other = saved.copy(sourceCollectionSettings = saved.sourceCollectionSettings.copy(location = qos))
			target(other) shouldBe target(other.copy(minTimeSeconds = 2))
		}
		for (level in 1..5) {
			val adopted = saved.copy(locationProfileVersion = 1, locationBalanceLevel = level)
			target(adopted) shouldBe target(adopted.copy(minTimeSeconds = 2))
			val global = adopted.copy(balanceProfileVersion = 1, overallBalanceLevel = level)
			target(global) shouldBe target(adopted)
		}
		target(saved.copy(locationEnabled = false)).enabled shouldBe false
	}
}
