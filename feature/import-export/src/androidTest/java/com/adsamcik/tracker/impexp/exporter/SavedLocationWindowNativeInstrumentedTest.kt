package com.adsamcik.tracker.impexp.exporter

import android.content.Context
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.adsamcik.tracker.impexp.portable.LocationFileJsonV1
import com.adsamcik.tracker.impexp.portable.LocationFileOrigin
import com.adsamcik.tracker.impexp.portable.LocationFilePointV1
import com.adsamcik.tracker.shared.base.database.AppDatabase
import com.adsamcik.tracker.shared.base.database.data.CollectedDataDeletionOperationEntity
import com.adsamcik.tracker.shared.base.database.data.LocationFileIdentityEntity
import com.adsamcik.tracker.shared.base.database.data.LocationPointCorrection
import com.adsamcik.tracker.shared.base.database.data.OrganizationAnnotationEntity
import com.adsamcik.tracker.sqlite.runtime.SQLiteXSupportSQLiteOpenHelperFactory
import com.adsamcik.tracker.stats.api.repository.OrganizationSessionId
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the generated Room query and both interval exporters against SQLiteX, with no live data. */
@RunWith(AndroidJUnit4::class)
class SavedLocationWindowNativeInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test(timeout = 120_000L)
    fun retainedWindowIncludesTheLastWitnessAndFallsBackAfterOneMoreEdit() = withHistory { db, epoch ->
        assertPage(db, null, null, (FLOOR..95_255L).toList())
        db.withTransaction {
            for (id in 95_001L..95_064L) move(db, epoch, id, FLOOR - 1)
        }
        assertPage(db, null, null, listOf(FLOOR) + (95_065L..95_319L))
        // Exactly 256 eligible keys in (95_000, 95_320]. The cursor consumed the floor itself.
        assertPage(db, FLOOR, FLOOR, (95_065L..95_320L).toList())
        assertPage(db, 95_320L, 95_320L, (95_321L..95_576L).toList())
        move(db, epoch, 95_065L, FLOOR - 1)
        assertPage(db, null, null, listOf(FLOOR) + (95_066L..95_320L))
        // Only 255 witnesses remain. A bound at 95_320 would lose the last point.
        assertPage(db, FLOOR, FLOOR, (95_066L..95_321L).toList())
        assertPage(db, 95_321L, 95_321L, (95_322L..95_577L).toList())
    }

    @Test(timeout = 120_000L)
    fun floorTiesSurviveFencesCancellationAndBothExportPaths() = withHistory { db, epoch ->
        db.openHelper.writableDatabase.execSQL(
            "UPDATE location_sample SET time_ms = 95000 WHERE id BETWEEN 95000 AND 95299",
        )
        move(db, epoch, 1L, FLOOR)
        val ids = listOf(1L) + (FLOOR..LAST)
        // The moved point and 300 tied keys cross the first page boundary.
        assertPage(db, null, null, ids.take(256))
        assertPage(db, 1L, 1L, ids.take(256))
        assertPage(db, FLOOR, 95_254L, ids.drop(256).take(256))
        assertPage(db, 95_510L, 95_510L, ids.drop(512), LAST)
        assertPage(db, LAST, LAST, emptyList(), LAST)

        val end = LAST + 1
        db.organizationAnnotationDao().insert(
            OrganizationAnnotationEntity("retro", 0L, end, end, null, FLOOR, end, "UTC", "retro", null, false, null),
        )
        val request = SessionLocationFileRequest(OrganizationSessionId.Annotation("retro"), 0L, epoch)
        val exporter = LocationFileExporter()
        val saved: WindowExport = { out, verify ->
            exporter.exportAfter(context, emptySequence(), out, 0L..LAST, null, null, db, verify)
        }
        val session: WindowExport = { out, verify ->
            exporter.exportSession(context, request, out, db, verifyCollectedDataAccess = verify)
        }

        checkFences(db, epoch, saved, session)
        checkCancellation(db, saved)
        checkCancellation(db, session)
        // Pin names only after rollback checks so the same fixture also works on the original query.
        db.withTransaction {
            for (id in ids) {
                val identity = if (id == 1L) {
                    LocationFileIdentityEntity("point:1", id, true, "BACKGROUND", "imported-path", 7L)
                } else {
                    LocationFileIdentityEntity("point:$id", id, false, "unknown")
                }
                assertTrue(db.locationFileIdentityDao().insertIfAbsent(identity) != -1L)
            }
        }
        val bytes = export(ids, saved)
        assertArrayEquals(bytes, export(ids, session))
    }

    private suspend fun assertPage(
        db: AppDatabase,
        time: Long?,
        id: Long?,
        expected: List<Long>,
        end: Long = LAST_RAW,
    ) {
        val dao = db.locationPurposeDao()
        val rows = dao.savedFileChunk(0L, end, time, id, 256)
        assertEquals(expected, rows.map { it.sample.id })
        // This independent ID lookup shares the projection but has no witness or cursor predicate.
        // The fixture has no duplicate edges, so its nullable edge columns must also agree.
        if (expected.isNotEmpty()) {
            assertEquals(dao.savedFileSamples(expected), rows)
        }
    }

    private suspend fun move(db: AppDatabase, epoch: Long, id: Long, time: Long) {
        val sample = db.locationSampleDao().byIds(listOf(id)).single()
        db.locationPointCorrectionDao().replace(LocationPointCorrection.from(id, epoch, id, sample.copy(timeMs = time)))
    }

    private suspend fun checkFences(db: AppDatabase, epoch: Long, saved: WindowExport, session: WindowExport) {
        val journal = db.collectedDataDeletionOperationDao()
        val phases = CollectedDataDeletionOperationEntity.RETENTION_PHASES
        journal.insert(CollectedDataDeletionOperationEntity("test", epoch + 1, FLOOR, 0L, phases.first(), 1L))
        val active = phases.takeWhile { it != CollectedDataDeletionOperationEntity.PHASE_RETENTION_FINAL }
        assertEquals(6, active.size)
        active.forEachIndexed { index, phase ->
            assertEquals(phase, journal.activeRetentionFloorSettlement()?.phase)
            assertPage(db, null, null, emptyList())
            if (index == 0) {
                for (write in listOf(saved, session)) {
                    val output = ByteArrayOutputStream()
                    assertTrue(write(output) {} is ExportResult.Error)
                    assertEquals(0, output.size())
                }
            }
            assertEquals(
                1,
                journal.compareAndSetRetentionPhase("test", epoch + 1, FLOOR, phase, phases[index + 1], 2L + index),
            )
        }
        assertNull(journal.activeRetentionFloorSettlement())
        assertPage(db, null, null, listOf(1L) + (FLOOR..95_254L))
    }

    private suspend fun checkCancellation(db: AppDatabase, write: WindowExport) {
        val output = ByteArrayOutputStream()
        val before = spoolNames()
        val identities = db.locationFileIdentityDao()
        assertNull(identities.bySampleId(1L))
        var checks = 0
        try {
            write(output) {
                // Both paths verify once per row plus page and transaction boundaries.
                if (++checks == 270) {
                    throw CancellationException("cancel in page two")
                }
            }
            error("Cancellation was swallowed")
        } catch (cancelled: CancellationException) {
            assertEquals("cancel in page two", cancelled.message)
        }
        assertEquals(270, checks)
        assertEquals(0, output.size())
        assertEquals(before, spoolNames())
        assertNull(identities.bySampleId(1L))
        assertNull(identities.bySampleId(95_255L))
    }

    private fun spoolNames(): Set<String> = File(context.cacheDir, "portable-export-spool")
        .list().orEmpty().filter { it.startsWith("tracker-portable-export-spool-v1-portable-location-v1-") }.toSet()

    private suspend fun export(ids: List<Long>, write: WindowExport): ByteArray {
        val output = ByteArrayOutputStream()
        val before = spoolNames()
        assertEquals(ExportResult.Success(602, LAST, LAST), write(output) {})
        assertEquals(before, spoolNames())
        val bytes = output.toByteArray()
        val points = mutableListOf<LocationFilePointV1>()
        assertEquals(602, LocationFileJsonV1().read(bytes.inputStream()) { points += it })
        assertEquals(ids.map { "point:$it" }, points.map { it.pointId })
        val expectedTimes = ids.map {
            if (it < 95_300L) {
                FLOOR
            } else {
                it
            }
        }
        assertEquals(expectedTimes, points.map { it.measurement.timeMs })
        assertEquals(LocationFileOrigin.BACKGROUND, points.first().origin)
        assertEquals("imported-path", points.first().pathId)
        assertEquals(7L, requireNotNull(points.first().sequence))
        assertTrue(points.drop(1).all { it.origin == LocationFileOrigin.UNKNOWN && it.pathId == null })
        assertTrue(points.all { it.measurement.latE7 == null && it.measurement.lonE7 == null })
        return bytes
    }

    private fun withHistory(test: suspend (AppDatabase, Long) -> Unit) = runBlocking<Unit> {
        assertEquals("com.adsamcik.tracker.impexp.test", context.packageName)
        val name = "saved-window-${UUID.randomUUID()}.db"
        val db = AppDatabase.fileBuilder(context, name)
            .openHelperFactory(SQLiteXSupportSQLiteOpenHelperFactory(preserveDatabaseFilesOnCorruption = true))
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING).build()
        try {
            val state = db.sourceEvidenceStateDao()
            state.ensure()
            val epoch = requireNotNull(state.get()).collectedDataEpoch
            assertEquals(1, state.updateLifecycle(epoch, FLOOR, LAST_RAW))
            // Match the archived host fixture without 100,000 individual DAO calls.
            db.openHelper.writableDatabase.execSQL(
                """
                INSERT INTO location_sample(id, time_ms, elapsed_realtime_nanos, provider, quality, created_at)
                WITH RECURSIVE keys(n) AS (VALUES(1) UNION ALL SELECT n + 1 FROM keys WHERE n < 100000)
                SELECT n, n, 1, 'fused', 'HIGH', 1 FROM keys
                """.trimIndent(),
            )
            assertEquals(LAST_RAW, db.locationSampleDao().countAll())
            test(db, epoch)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    private companion object {
        const val FLOOR = 95_000L
        const val LAST = 95_600L
        const val LAST_RAW = 100_000L
    }
}

private typealias WindowExport = suspend (ByteArrayOutputStream, () -> Unit) -> ExportResult
