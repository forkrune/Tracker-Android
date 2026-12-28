package com.adsamcik.tracker.shared.base.database

import android.content.Context
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.adsamcik.tracker.shared.base.database.data.PendingSignalEntity
import com.adsamcik.tracker.shared.base.database.data.QuarantinedSignalEntity
import com.adsamcik.tracker.shared.base.database.data.SourceDestinationOwnerEntity
import com.adsamcik.tracker.sqlite.runtime.SQLiteXSupportSQLiteOpenHelperFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PendingSignalClaimSQLiteXInstrumentedTest {
	private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

	@Before fun prepare() { context.deleteDatabase(NAME) }
	@After fun cleanup() { context.deleteDatabase(NAME) }

	@Test
	fun reusedTokenCannotSpendAttemptAndFreshClaimsReturnAllFields() = runBlocking<Unit> {
		withDatabase { database ->
			val claim = database.pendingSignalClaimDao()
			val pending = database.pendingSignalDao()
			val held = signal("held").copy(claimToken = "existing", claimExpiresAt = 501L)
			val expired = signal("expired").copy(
				claimToken = "prior",
				claimExpiresAt = 500L,
				deliveryAttemptCount = 2,
				stepsWriterOwner = SourceDestinationOwnerEntity.OWNER_STEPS_SESSION_FACTS,
				stepsWriterOwnerGeneration = 3L,
				pressureWriterOwner = SourceDestinationOwnerEntity.OWNER_PRESSURE_SESSION_FACTS,
				pressureWriterOwnerGeneration = 7L,
			)
			val ids = pending.insertAll(listOf(held, expired))
			assertTrue(claim.claimOldestAvailable("existing", 500L, 900L, 1).isEmpty())
			assertTrue(claim.claimOldestAvailable("prior", 500L, 900L, 1).isEmpty())
			assertEquals(listOf(held.copy(id = ids[0]), expired.copy(id = ids[1])), pending.getOldestAcrossSessions())

			val a = async { claim.claimOldestAvailable("first", 500L, 900L, 1) }
			val b = async { claim.claimOldestAvailable("second", 500L, 900L, 1) }
			val first = a.await()
			val second = b.await()
			val token = if (first.isNotEmpty()) {
				"first"
			} else {
				"second"
			}
			assertEquals(
				listOf(expired.copy(id = ids[1], claimToken = token, claimExpiresAt = 900L, deliveryAttemptCount = 3)),
				first + second,
			)
			assertEquals(listOf(held.copy(id = ids[0])), claim.getClaimedByToken("existing", 1))
		}
	}

	@Test
	fun constructorFailureRollsBackBothLeasesAcrossReopen() = runBlocking<Unit> {
		val ids = withDatabase { database ->
			val pending = database.pendingSignalDao()
			val rows = pending.insertAll(listOf(signal("valid"), signal("invalid")))
			database.withTransaction {
				val writer = database.openHelper.writableDatabase
				writer.execSQL("DROP TRIGGER validate_pending_signal_writer_owners_update")
				writer.execSQL("PRAGMA ignore_check_constraints = ON")
				try {
					writer.execSQL("UPDATE pending_signal SET steps_writer_owner_generation = 1 WHERE signal_id = 'invalid'")
				} finally {
					writer.execSQL("PRAGMA ignore_check_constraints = OFF")
					createTrackingOwnerValidationTriggers(writer)
				}
			}
			val claim = database.pendingSignalClaimDao()
			assertEquals(rows, claim.selectClaimableIds("rejected", 500L, 2))
			val failure = runCatching { claim.claimOldestAvailable("rejected", 500L, 900L, 2) }.exceptionOrNull()
			assertTrue(failure.toString(), failure is IllegalArgumentException)
			assertEquals("Pending Steps writer owner and generation must be supplied together", failure?.message)
			rows
		}

		withDatabase { database ->
			val writer = database.openHelper.writableDatabase
			writer.query(
				"SELECT id, claim_token, claim_expires_at, delivery_attempt_count, steps_writer_owner_generation " +
					"FROM pending_signal ORDER BY id",
			).use { cursor ->
				ids.forEachIndexed { index, id ->
					assertTrue(cursor.moveToNext())
					assertEquals(id, cursor.getLong(0))
					assertTrue(cursor.isNull(1))
					assertTrue(cursor.isNull(2))
					assertEquals(0, cursor.getInt(3))
					if (index == 0) {
						assertTrue(cursor.isNull(4))
					} else {
						assertEquals(1L, cursor.getLong(4))
					}
				}
				assertFalse(cursor.moveToNext())
			}
			writer.execSQL("UPDATE pending_signal SET steps_writer_owner_generation = NULL WHERE signal_id = 'invalid'")
			val reclaimed = database.pendingSignalClaimDao().claimOldestAvailable("recovered", 500L, 900L, 2)
			assertEquals(ids, reclaimed.map(PendingSignalEntity::id))
			assertEquals(listOf(1, 1), reclaimed.map(PendingSignalEntity::deliveryAttemptCount))
		}
	}

	@Test
	fun cancellationAfterUpdateAndPartialUpdateBothRollBack() = runBlocking<Unit> {
		withDatabase { database ->
			val claim = database.pendingSignalClaimDao()
			val pending = database.pendingSignalDao()
			val rows = listOf(signal("first"), signal("second"))
			val ids = pending.insertAll(rows)
			val original = rows.zip(ids) { row, id -> row.copy(id = id) }
			val cancelled = runCatching {
				database.withTransaction<Unit> {
					assertEquals(ids, claim.claimOldestAvailable("cancelled", 500L, 900L, 2).map(PendingSignalEntity::id))
					throw CancellationException("cancel claim transaction")
				}
			}.exceptionOrNull()
			assertTrue(cancelled is CancellationException)
			assertEquals(original, pending.getOldestAcrossSessions())

			val writer = database.openHelper.writableDatabase
			writer.execSQL(
				"CREATE TRIGGER ignore_second_test_claim BEFORE UPDATE OF claim_token ON pending_signal " +
					"WHEN OLD.signal_id = 'second' BEGIN SELECT RAISE(IGNORE); END",
			)
			try {
				val failure = runCatching { claim.claimOldestAvailable("partial", 500L, 900L, 2) }.exceptionOrNull()
				assertEquals("Pending signal claim did not update every selected row", failure?.message)
				assertEquals(original, pending.getOldestAcrossSessions())
			} finally {
				writer.execSQL("DROP TRIGGER ignore_second_test_claim")
			}
		}
	}

	@Test
	fun reclaimFencesOldOwnerAndQuarantineSurvivesReopenBesideSibling() = runBlocking<Unit> {
		val terminal = withDatabase { database ->
			val claim = database.pendingSignalClaimDao()
			val pending = database.pendingSignalDao()
			val malformed = signal("malformed").copy(signalJson = "{")
			val sibling = signal("sibling")
			val ids = pending.insertAll(listOf(malformed, sibling))
			assertEquals(ids, claim.claimOldestAvailable("old", 500L, 501L, 2).map(PendingSignalEntity::id))
			val owned = claim.claimOldestAvailable("new", 501L, 900L, 2)
			assertEquals(ids, owned.map(PendingSignalEntity::id))
			assertEquals(listOf(2, 2), owned.map(PendingSignalEntity::deliveryAttemptCount))

			val bad = owned.first()
			val quarantine = QuarantinedSignalEntity(
				sourcePendingId = bad.id,
				signalId = bad.signalId,
				sessionId = bad.sessionId,
				envelopeVersion = bad.envelopeVersion,
				payloadChecksum = bad.payloadChecksum,
				signalJson = bad.signalJson,
				createdAt = bad.createdAt,
				acquiredAtMs = bad.acquiredAtMs,
				deliveryAttemptCount = bad.deliveryAttemptCount,
				failureReason = "malformed_payload",
				quarantinedAt = 502L,
			)
			assertEquals(0, claim.deleteClaimedByIds(ids, "old"))
			assertEquals(0, claim.releaseClaim("old"))
			assertFalse(claim.quarantineClaimed(quarantine, "old"))
			assertEquals(0, database.quarantinedSignalDao().countAll())
			assertTrue(claim.quarantineClaimed(quarantine, "new"))
			assertEquals(listOf(owned.last()), pending.getOldestAcrossSessions())
			quarantine
		}

		withDatabase { database ->
			val entry = database.quarantinedSignalDao().observeRecent().first().single()
			assertEquals(terminal.copy(id = entry.id), entry)
			val sibling = database.pendingSignalClaimDao().claimOldestAvailable("after-reopen", 900L, 1_000L, 2)
				.single()
			assertEquals("sibling", sibling.signalId)
			assertEquals(3, sibling.deliveryAttemptCount)
		}
	}

	private fun signal(id: String) = PendingSignalEntity(
		signalId = id,
		sessionId = 7L,
		envelopeVersion = 1,
		payloadChecksum = "fixture-checksum",
		signalJson = "{}",
		createdAt = 200L,
		capturedEpoch = 4L,
		acquiredAtMs = 100L,
	)

	private suspend fun <T> withDatabase(block: suspend (AppDatabase) -> T): T {
		val database = AppDatabase.fileBuilder(context, NAME)
			.openHelperFactory(SQLiteXSupportSQLiteOpenHelperFactory(preserveDatabaseFilesOnCorruption = true))
			.setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
			.build()
		try {
			return block(database)
		} finally {
			database.close()
		}
	}

	private companion object { const val NAME = "pending_signal_claim_sqlite_x_test.db" }
}
