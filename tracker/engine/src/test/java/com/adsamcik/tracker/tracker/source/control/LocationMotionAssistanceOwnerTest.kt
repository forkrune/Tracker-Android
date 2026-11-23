package com.adsamcik.tracker.tracker.source.control

import com.adsamcik.tracker.activity.api.registration.ActivityMotionAssistance
import com.adsamcik.tracker.activity.api.registration.ActivityRegistrationArbiter
import com.adsamcik.tracker.activity.api.registration.ActivityRegistrationOwner
import com.adsamcik.tracker.activity.api.registration.ActivityRegistrationResult
import com.adsamcik.tracker.activity.api.registration.ActivityRegistrationSnapshot
import com.adsamcik.tracker.activity.api.registration.ActivityRegistrationStatus
import com.adsamcik.tracker.activity.api.registration.LocationMotionPurpose
import com.adsamcik.tracker.shared.base.database.AppDatabase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class LocationMotionAssistanceOwnerTest {
	@Test
	fun `unavailable optional authority still configures Location motion and closes exact scope`() = runTest {
		// Storage/registration unavailability must never make Location-only adaptation conditional.
		val database = mockk<AppDatabase>()
		val controller = mockk<CollectionMotionController>(relaxed = true)
		val arbiter = mockk<ActivityRegistrationArbiter>(relaxed = true)
		val assistance = mockk<ActivityMotionAssistance> {
			every { hints } returns emptyFlow()
		}
		val owner = LocationMotionAssistanceOwner(database, mockk(), mockk(), arbiter, assistance,
			controller, backgroundScope)
		val scope = LocationMotionScope("shared", "boot", 10L, "host",
			setOf(LocationMotionPurpose.CAPTURE))
		owner.reconcile(scope)
		verify { controller.configureScope("shared", "boot", 10L) }
		coVerify(exactly = 0) { arbiter.setDemand(any(), any()) }
		owner.reconcile(null)
		verify { controller.stopScope("shared") }
		coVerify { arbiter.clearDemand(ActivityRegistrationOwner.LOCATION_MOTION_ASSISTANCE) }
	}

	@Test
	fun `watchdog skips only acknowledged helper absence and retries explicit cleanup`() = runTest {
		val helper = ActivityRegistrationOwner.LOCATION_MOTION_ASSISTANCE
		val inactive = ActivityRegistrationSnapshot(false, null, emptySet(), null, emptySet())
		val failed = ActivityRegistrationResult(ActivityRegistrationStatus.DEGRADED, inactive, retryable = true)
		val settled = ActivityRegistrationResult(ActivityRegistrationStatus.APPLIED, inactive)
		val arbiter = mockk<ActivityRegistrationArbiter>()
		coEvery { arbiter.clearDemand(helper) } returnsMany listOf(failed, settled, settled, settled, settled)
		every { arbiter.snapshot() } returnsMany (List(3) { inactive } + inactive.copy(owners = setOf(helper)))
		val assistance = mockk<ActivityMotionAssistance> { every { hints } returns emptyFlow() }
		val owner = LocationMotionAssistanceOwner(mockk(), mockk(), mockk(), arbiter, assistance,
			mockk(relaxed = true), backgroundScope)

		owner.reconcile(null, fromWatchdog = true)
		owner.reconcile(null, fromWatchdog = true)
		repeat(3) { owner.reconcile(null, fromWatchdog = true) }
		coVerify(exactly = 2) { arbiter.clearDemand(helper) }

		// A sibling retry can remain necessary even if the arbiter still publishes the same snapshot.
		owner.reconcile(null, fromWatchdog = true)
		coVerify(exactly = 3) { arbiter.clearDemand(helper) }
		owner.reconcile(null, fromWatchdog = true)
		owner.reconcile(null)
		coVerify(exactly = 5) { arbiter.clearDemand(helper) }
	}

	@Test
	fun `live join and leave keeps the same Location motion scope`() = runTest {
		val controller = mockk<CollectionMotionController>(relaxed = true)
		val assistance = mockk<ActivityMotionAssistance> { every { hints } returns emptyFlow() }
		val owner = LocationMotionAssistanceOwner(mockk(), mockk(), mockk(), mockk(relaxed = true),
			assistance, controller, backgroundScope)
		val background = LocationMotionScope("shared", "boot", 10L, "host",
			setOf(LocationMotionPurpose.BACKGROUND))
		owner.reconcile(background)
		owner.reconcile(background.copy(purposes = LocationMotionPurpose.entries.toSet()))
		owner.reconcile(background)
		verify(exactly = 0) { controller.stopScope(any()) }
		verify(exactly = 3) { controller.configureScope("shared", "boot", 10L) }
	}
}
