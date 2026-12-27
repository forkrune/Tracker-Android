package com.adsamcik.tracker.activity.api.registration

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ActivityRegistrationCommitTest {
	@Test
	fun `caller cancellation during worker exit cannot skip publication after commit`() = runTest {
		val releaseWorker = CompletableDeferred<Unit>()
		val events = mutableListOf<String>()
		val acceptance = async {
			currentCoroutineContext().cancel()
			commitActivityRegistration(publish = { events += "published" }) {
				// Model Room's child resuming the transaction caller before the child returns.
				CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
					releaseWorker.await()
				}
				events += "committed"
				Unit
			}
			currentCoroutineContext().ensureActive()
			events += "continued"
		}
		runCurrent()
		acceptance.isCompleted shouldBe false
		releaseWorker.complete(Unit)
		acceptance.join()

		acceptance.isCancelled shouldBe true
		events shouldBe listOf("committed", "published")
	}

	@Test
	fun `rejection and storage failure never publish a reservation`() = runTest {
		var publications = 0
		commitActivityRegistration<Unit>(publish = { publications++ }) { null } shouldBe null
		val failure = IllegalStateException("storage unavailable")
		runCatching {
			commitActivityRegistration<Unit>(publish = { publications++ }) { throw failure }
		}.exceptionOrNull() shouldBe failure
		publications shouldBe 0
	}
}
