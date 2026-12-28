package com.adsamcik.tracker.points

import com.adsamcik.tracker.points.event.PointsDomainEventConsumer
import com.adsamcik.tracker.shared.base.concurrency.DispatchersProvider
import com.adsamcik.tracker.stats.api.repository.DomainEventRepository
import io.kotest.matchers.shouldBe
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
@DisplayName("PointsInitializer")
class PointsInitializerTest {

	private val consumer: PointsDomainEventConsumer = mockk(relaxed = true)
	private val domainEventRepository: DomainEventRepository = mockk(relaxed = true)

	@Nested
	inner class Priority {
		@Test
		fun `priority is 40`() = runTest {
			val dispatcher = UnconfinedTestDispatcher(testScheduler)
			val dispatchers = testDispatchers(dispatcher)
			val initializer = PointsInitializer(
				appScope = backgroundScope,
				dispatchers = dispatchers,
				consumer = consumer,
				domainEventRepository = domainEventRepository,
                trackingHistory = mockk { every { observeSessionRewardChanges() } returns kotlinx.coroutines.flow.emptyFlow() },
                trackingStartupGate = mockk { every { runtimeReadyChanges } returns kotlinx.coroutines.flow.emptyFlow() },
			)
			initializer.priority shouldBe 40
		}
	}

	@Nested
	inner class Initialize {
		@Test
		fun `calls processUnconsumed on initialization`() = runTest {
			val dispatcher = UnconfinedTestDispatcher(testScheduler)
			val dispatchers = testDispatchers(dispatcher)
			val eventFlow = MutableSharedFlow<Unit>()
			every { domainEventRepository.observeEventChanges() } returns eventFlow

			val initializer = PointsInitializer(
				appScope = backgroundScope,
				dispatchers = dispatchers,
				consumer = consumer,
				domainEventRepository = domainEventRepository,
                trackingHistory = mockk { every { observeSessionRewardChanges() } returns kotlinx.coroutines.flow.emptyFlow() },
                trackingStartupGate = mockk { every { runtimeReadyChanges } returns kotlinx.coroutines.flow.emptyFlow() },
			)

			initializer.initialize()
			advanceUntilIdle()

			coVerify(atLeast = 1) { consumer.processUnconsumed() }
		}

		@Test
		fun `calls processUnconsumed again when events are emitted`() = runTest {
			val dispatcher = UnconfinedTestDispatcher(testScheduler)
			val dispatchers = testDispatchers(dispatcher)
			val eventFlow = MutableSharedFlow<Unit>()
			every { domainEventRepository.observeEventChanges() } returns eventFlow

			val initializer = PointsInitializer(
				appScope = backgroundScope,
				dispatchers = dispatchers,
				consumer = consumer,
				domainEventRepository = domainEventRepository,
                trackingHistory = mockk { every { observeSessionRewardChanges() } returns kotlinx.coroutines.flow.emptyFlow() },
                trackingStartupGate = mockk { every { runtimeReadyChanges } returns kotlinx.coroutines.flow.emptyFlow() },
			)

			initializer.initialize()
			advanceUntilIdle()

			eventFlow.emit(Unit)
			advanceUntilIdle()

			coVerify(atLeast = 2) { consumer.processUnconsumed() }
		}

		@Test
		fun `uses the wake signal without reading a payload window`() = runTest {
			val dispatcher = UnconfinedTestDispatcher(testScheduler)
			val dispatchers = testDispatchers(dispatcher)
			val eventFlow = MutableSharedFlow<Unit>()
			every { domainEventRepository.observeEventChanges() } returns eventFlow

			val initializer = PointsInitializer(
				appScope = backgroundScope,
				dispatchers = dispatchers,
				consumer = consumer,
				domainEventRepository = domainEventRepository,
                trackingHistory = mockk { every { observeSessionRewardChanges() } returns kotlinx.coroutines.flow.emptyFlow() },
                trackingStartupGate = mockk { every { runtimeReadyChanges } returns kotlinx.coroutines.flow.emptyFlow() },
			)

			initializer.initialize()
			advanceUntilIdle()

			coVerify(exactly = 1) { consumer.processUnconsumed() }
			eventFlow.emit(Unit)
			advanceUntilIdle()
			coVerify(exactly = 2) { consumer.processUnconsumed() }

			verify(exactly = 1) { domainEventRepository.observeEventChanges() }
			confirmVerified(domainEventRepository)
		}
	}

    @Test fun `reopening storage retries reward work even without another saved-data change`() = runTest {
        val changes = MutableSharedFlow<Unit>(replay = 1)
        val readiness = MutableSharedFlow<Unit>(replay = 1)
        val events = MutableSharedFlow<Unit>()
        every { domainEventRepository.observeEventChanges() } returns events
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val initializer = PointsInitializer(backgroundScope, testDispatchers(dispatcher), consumer, domainEventRepository,
            mockk { every { observeSessionRewardChanges() } returns changes },
            mockk { every { runtimeReadyChanges } returns readiness })
        initializer.initialize()
        changes.emit(Unit)
        advanceUntilIdle()
        coVerify(exactly = 0) { consumer.reconcileSessionEffects() }
        readiness.emit(Unit)
        advanceUntilIdle()
        coVerify(exactly = 1) { consumer.reconcileSessionEffects() }
        // Restore may deliver its only invalidation while collection/storage is still closed.
        readiness.emit(Unit)
        advanceUntilIdle()
        coVerify(exactly = 2) { consumer.reconcileSessionEffects() }
    }

	private fun testDispatchers(dispatcher: CoroutineDispatcher) =
		object : DispatchersProvider {
			override val io: CoroutineDispatcher = dispatcher
			override val default: CoroutineDispatcher = dispatcher
			override val main: CoroutineDispatcher = dispatcher
			override val unconfined: CoroutineDispatcher = dispatcher
		}
}
