package com.adsamcik.tracker.activity

import android.content.Context
import com.adsamcik.tracker.activity.event.ActivityDomainEventConsumer
import com.adsamcik.tracker.activity.receiver.ActivityCallbackRetryOwner
import com.adsamcik.tracker.shared.base.concurrency.DispatchersProvider
import com.adsamcik.tracker.shared.base.data.SessionActivity
import com.adsamcik.tracker.shared.base.database.dao.ActivityDao
import com.adsamcik.tracker.stats.api.repository.DomainEventRepository
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
@DisplayName("ActivityModuleInitializer")
class ActivityModuleInitializerTest {
	private val context: Context = mockk(relaxed = true) {
		every { getString(any()) } returns "activity"
	}
	private val activityDao: ActivityDao = mockk(relaxed = true)
	private val consumer: ActivityDomainEventConsumer = mockk(relaxed = true)
	private val domainEventRepository: DomainEventRepository = mockk(relaxed = true)
	private val callbackRetryOwner: ActivityCallbackRetryOwner = mockk(relaxed = true)

	@Nested
	inner class Priority {
		@Test
		fun `priority is 10`() = runTest {
			val initializer = initializer(MutableSharedFlow(), UnconfinedTestDispatcher(testScheduler))

			initializer.priority shouldBe 10
		}
	}

	@Nested
	inner class Initialize {
		@Test
		fun `drains backlog on initialization`() = runTest {
			val eventFlow = MutableSharedFlow<Unit>()
			val initializer = initializer(eventFlow, UnconfinedTestDispatcher(testScheduler))

			initializer.initialize()
			advanceUntilIdle()

			coVerify(atLeast = 1) { consumer.processUnconsumed() }
		}

		@Test
		fun `observes live domain events and drains backlog again`() = runTest {
			val eventFlow = MutableSharedFlow<Unit>()
			val initializer = initializer(eventFlow, UnconfinedTestDispatcher(testScheduler))

			initializer.initialize()
			advanceUntilIdle()
			eventFlow.emit(Unit)
			advanceUntilIdle()

			coVerify(atLeast = 2) { consumer.processUnconsumed() }
			coVerify { domainEventRepository.observeEventChanges() }
		}
	}

	@Test
	fun `overlapping wakes finish the accepted activity batch before the next drain`() = runTest {
		val events = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
		val release = CompletableDeferred<Unit>()
		val completed = mutableListOf<Int>()
		var starts = 0
		coEvery { consumer.processUnconsumed() } coAnswers {
			val attempt = ++starts
			if (attempt == 2) release.await()
			completed.add(attempt)
			Unit
		}
		initializer(events, UnconfinedTestDispatcher(testScheduler)).initialize()
		events.emit(Unit)
		events.emit(Unit)
		completed shouldBe listOf(1)
		release.complete(Unit)
		advanceUntilIdle()
		completed shouldBe listOf(1, 2, 3)
		coVerify(exactly = 0) { domainEventRepository.observeEvents(any()) }
	}

	private fun TestScope.initializer(
		eventFlow: MutableSharedFlow<Unit>,
		dispatcher: CoroutineDispatcher,
	): ActivityModuleInitializer {
		coEvery { activityDao.insert(any<Collection<SessionActivity>>()) } returns emptyList()
		every { domainEventRepository.observeEventChanges() } returns eventFlow
		return ActivityModuleInitializer(
			context = context,
			appScope = backgroundScope,
			dispatchers = testDispatchers(dispatcher),
			activityDao = activityDao,
			consumer = consumer,
			domainEventRepository = domainEventRepository,
			callbackRetryOwner = callbackRetryOwner,
		)
	}

	private fun testDispatchers(dispatcher: CoroutineDispatcher) =
		object : DispatchersProvider {
			override val io: CoroutineDispatcher = dispatcher
			override val default: CoroutineDispatcher = dispatcher
			override val main: CoroutineDispatcher = dispatcher
			override val unconfined: CoroutineDispatcher = dispatcher
		}
}
