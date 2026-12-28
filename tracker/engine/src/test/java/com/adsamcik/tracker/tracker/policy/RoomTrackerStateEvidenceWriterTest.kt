package com.adsamcik.tracker.tracker.policy

import android.app.Application
import android.database.sqlite.SQLiteConstraintException
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.adsamcik.tracker.shared.base.database.AppDatabase
import com.adsamcik.tracker.shared.base.database.data.SourceEvidenceState
import com.adsamcik.tracker.shared.base.database.data.TrackerStateEvent
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomTrackerStateEvidenceWriterTest {
	private lateinit var database: AppDatabase
	private lateinit var writer: RoomTrackerStateEvidenceWriter

	@Before
	fun setUp() {
		val context: Application = ApplicationProvider.getApplicationContext()
		database = AppDatabase.testDatabase(context)
		writer = RoomTrackerStateEvidenceWriter(database)
	}

	@After
	fun tearDown() = database.close()

	@Test
	fun `bootstraps missing state and preserves every lease when wall time regresses`() = runTest {
		sql("DELETE FROM source_evidence_state")
		append(TrackerStateEvent.START, 0L, 500L)
		sql(
			"CREATE TRIGGER reject_second_bootstrap BEFORE INSERT ON source_evidence_state " +
				"BEGIN SELECT RAISE(ABORT, 'unexpected bootstrap'); END",
		)
		append(TrackerStateEvent.HEARTBEAT, 30L, 450L)
		append(TrackerStateEvent.HEARTBEAT, 60L, 450L)
		append(TrackerStateEvent.POLICY_TRANSITION, 61L, 450L)
		append(TrackerStateEvent.STOP, 62L, 400L)
		val events = events()
		events.map { it.state } shouldBe listOf(
			TrackerStateEvent.START, TrackerStateEvent.HEARTBEAT, TrackerStateEvent.HEARTBEAT,
			TrackerStateEvent.POLICY_TRANSITION, TrackerStateEvent.STOP,
		)
		events.map { it.sourceRevision } shouldBe (1L..5L).toList()
		events.map { it.wallTimeMs } shouldBe listOf(500L, 450L, 450L, 450L, 400L)
		events.map { it.activeLeaseExpiresElapsedNanos } shouldBe
			listOf(120L, 150L, 180L, 181L, null).map { it?.times(NANOS) }
		state() shouldBe SourceEvidenceState(revision = 5L, updatedAtMs = 400L)
		val session = requireNotNull(database.trackerStateEventDao().getLatestCompletedSession())
		session.startElapsedRealtimeNanos shouldBe 0L
		session.endElapsedRealtimeNanos shouldBe 62L * NANOS
	}

	@Test
	fun `repeated inputs remain separate events and retain deletion authority`() = runTest {
		val before = seed()
		repeat(2) { append(TrackerStateEvent.HEARTBEAT, 30L, 550L) }
		state() shouldBe before.copy(revision = before.revision + 2L, updatedAtMs = 550L)
		events().map { it.sourceRevision } shouldBe listOf(before.revision + 1L, before.revision + 2L)
	}

	@Test
	fun `concurrent first appends allocate one contiguous revision sequence`() = runTest {
		sql("DELETE FROM source_evidence_state")
		(1L..8L).map { tick ->
			async(Dispatchers.IO) { append(TrackerStateEvent.HEARTBEAT, tick, 550L) }
		}.awaitAll()
		val committed = events()
		committed.map { it.sourceRevision } shouldBe (1L..8L).toList()
		committed.map { it.elapsedRealtimeNanos }.sorted() shouldBe (1L..8L).map { it * NANOS }
		state() shouldBe SourceEvidenceState(revision = 8L, updatedAtMs = 550L)
	}

	@Test
	fun `zero updates against an existing singleton fail without a second insert`() = runTest {
		val before = seed()
		sql("CREATE TRIGGER refuse_update BEFORE UPDATE ON source_evidence_state BEGIN SELECT RAISE(IGNORE); END")
		sql(
			"CREATE TRIGGER reject_bootstrap BEFORE INSERT ON source_evidence_state " +
				"BEGIN SELECT RAISE(ABORT, 'unexpected bootstrap'); END",
		)
		shouldThrow<IllegalStateException> { append(TrackerStateEvent.HEARTBEAT, 30L, 550L) }
		state() shouldBe before
		events() shouldBe emptyList<TrackerStateEvent>()
	}

	@Test
	fun `failed event insert rolls back both revision and first bootstrap`() = runTest {
		sql("DELETE FROM source_evidence_state")
		sql(
			"CREATE TRIGGER refuse_event BEFORE INSERT ON tracker_state_event " +
				"BEGIN SELECT RAISE(ABORT, 'event rejected'); END",
		)
		shouldThrow<SQLiteConstraintException> { append(TrackerStateEvent.START, 0L, 500L) }
		state() shouldBe null
		val before = seed()
		shouldThrow<SQLiteConstraintException> { append(TrackerStateEvent.HEARTBEAT, 30L, 550L) }
		state() shouldBe before
		events() shouldBe emptyList<TrackerStateEvent>()
	}

	@Test
	fun `cancelled outer transaction publishes neither revision nor lease`() = runTest {
		val before = seed()
		shouldThrow<CancellationException> {
			database.withTransaction {
				append(TrackerStateEvent.HEARTBEAT, 30L, 550L)
				throw CancellationException("cancel before commit")
			}
		}
		state() shouldBe before
		events() shouldBe emptyList<TrackerStateEvent>()
	}

	private suspend fun seed(): SourceEvidenceState {
		sql("DELETE FROM source_evidence_state")
		val value = SourceEvidenceState(
			revision = 17L,
			collectedDataEpoch = 5L,
			retainedFromMs = 300L,
			deletedSourceEventHighWaterOrdinal = 77L,
			updatedAtMs = 350L,
			restoredDataEpochs = "1,2",
		)
		database.sourceEvidenceStateDao().ensure(value)
		return value
	}

	private suspend fun append(state: String, seconds: Long, wall: Long) {
		writer.append(
			clockDomainId = "session-a",
			elapsedRealtimeNanos = seconds * NANOS,
			wallTimeMs = wall,
			state = state,
			policy = "PASSIVE_LOW",
			reason = "fixture",
			activeLeaseExpiresElapsedNanos = if (state == TrackerStateEvent.STOP) { null } else { (seconds + 120L) * NANOS },
		)
	}

	private fun sql(statement: String) = database.openHelper.writableDatabase.execSQL(statement)

	private suspend fun state() = database.sourceEvidenceStateDao().get()

	private suspend fun events() = database.trackerStateEventDao().getBetween(0L, 1_000L).sortedBy { it.id }

	private companion object {
		const val NANOS = 1_000_000_000L
	}
}
