package com.adsamcik.tracker.shared.base.database

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.adsamcik.tracker.shared.base.database.data.LocationObservationDecision
import com.adsamcik.tracker.shared.base.database.data.SourceBrokerPurpose
import com.adsamcik.tracker.shared.base.database.data.SourceDestinationOwnerEntity
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies that changes to replay and Location history preserve data across Room upgrades. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SourceReplayIndexMigrationTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    @After fun cleanup() { context.deleteDatabase(NAME) }

    @Test fun `v30 reopens without losing data and source replay uses the ordered index`() {
        openV30().use { helper ->
            helper.writableDatabase.execSQL(
                "INSERT INTO source_evidence_state(id,revision,collected_data_epoch,updated_at_ms) VALUES(1,9,0,1000)",
            )
        }
        repeat(2) {
            val database = AppDatabase.fileBuilder(context, NAME)
                .openHelperFactory(DevelopmentV28ContainmentOpenHelperFactory(context, NAME,
                    FrameworkSQLiteOpenHelperFactory()))
                .allowMainThreadQueries().build()
            try {
                val raw = database.openHelper.writableDatabase
                assertEquals(CURRENT_DATABASE_VERSION, raw.version)
                raw.query("SELECT revision FROM source_evidence_state WHERE id=1").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(9L, it.getLong(0))
                }
                raw.query("PRAGMA index_info(idx_source_event_wal_source_ordinal)").use { cursor ->
                    val names = buildList { while (cursor.moveToNext()) add(cursor.getString(2)) }
                    assertEquals(listOf("source_kind", "admission_ordinal"), names)
                }
                raw.query("EXPLAIN QUERY PLAN SELECT * FROM source_event_wal WHERE source_kind=2 " +
                    "AND admission_ordinal>100 AND admission_ordinal<=10000 ORDER BY admission_ordinal LIMIT 64").use {
                    val details = buildList { while (it.moveToNext()) add(it.getString(3)) }.joinToString(" ")
                    assertTrue(details, details.contains("idx_source_event_wal_source_ordinal"))
                    assertTrue(details, !details.contains("TEMP B-TREE"))
                }
            } finally { database.close() }
        }
    }

    @Test fun `v31 Location identities upgrade with their measurements and unknown continuity preserved`() {
        openSchema(31).use { helper ->
            helper.writableDatabase.execSQL("INSERT INTO location_sample(id,time_ms,elapsed_realtime_nanos," +
                "lat_e7,lon_e7,provider,quality,created_at) VALUES(1,1000,0,500000000,140000000,'gps','HIGH',1000)")
            helper.writableDatabase.execSQL("INSERT INTO location_file_identity(" +
                "portable_id,sample_id,imported,reported_origin) VALUES('original-point',1,1,'unknown')")
        }
        repeat(2) {
            val database = AppDatabase.fileBuilder(context, NAME)
                .openHelperFactory(DevelopmentV28ContainmentOpenHelperFactory(context, NAME,
                    FrameworkSQLiteOpenHelperFactory()))
                .allowMainThreadQueries().build()
            try {
                val raw = database.openHelper.writableDatabase
                assertEquals(CURRENT_DATABASE_VERSION, raw.version)
                raw.query("SELECT i.portable_id,i.path_id,i.path_sequence,s.time_ms FROM location_file_identity i " +
                    "JOIN location_sample s ON s.id=i.sample_id").use {
                    assertTrue(it.moveToFirst())
                    assertEquals("original-point", it.getString(0))
                    assertTrue(it.isNull(1))
                    assertTrue(it.isNull(2))
                    assertEquals(1000L, it.getLong(3))
                }
            } finally { database.close() }
        }
    }

    @Test fun `v32 repairs only duplicate gaps and preserves the repair after replay evidence expires`() {
        openSchema(32).use { seedV32LocationHistory(it.writableDatabase) }
        repeat(2) { openCount ->
            val database = AppDatabase.fileBuilder(context, NAME)
                .openHelperFactory(DevelopmentV28ContainmentOpenHelperFactory(context, NAME,
                    FrameworkSQLiteOpenHelperFactory()))
                .allowMainThreadQueries().build()
            try {
                val raw = database.openHelper.writableDatabase
                assertEquals(CURRENT_DATABASE_VERSION, raw.version)
                raw.query("""
                    SELECT sample.id, sample.time_ms, edge.previous_sample_id, edge.last_duplicate_elapsed_nanos
                    FROM location_sample sample LEFT JOIN location_capture_duplicate_edge edge ON edge.sample_id = sample.id
                    ORDER BY sample.id
                """.trimIndent()).use { rows ->
                    assertEquals(3, rows.count)
                    assertTrue(rows.moveToNext())
                    assertEquals(1L, rows.getLong(0))
                    assertEquals(2_000L, rows.getLong(1))
                    assertTrue(rows.isNull(2))
                    assertTrue(rows.moveToNext())
                    assertEquals(3L, rows.getLong(0))
                    assertEquals(140_000L, rows.getLong(1))
                    assertEquals(1L, rows.getLong(2))
                    assertEquals(60_000_000_000L, rows.getLong(3))
                    assertTrue(rows.moveToNext())
                    assertEquals(5L, rows.getLong(0))
                    assertEquals(280_000L, rows.getLong(1))
                    assertTrue(rows.isNull(2))
                }
                if (openCount == 0) {
                    raw.execSQL("DELETE FROM source_event_wal")
                    raw.execSQL("DELETE FROM location_observation_decision")
                }
            } finally { database.close() }
        }
    }

    private fun seedV32LocationHistory(db: SupportSQLiteDatabase) {
        db.execSQL("""INSERT INTO location_sample
            (id,time_ms,elapsed_realtime_nanos,lat_e7,lon_e7,provider,quality,created_at)
            VALUES (1,2000,2000000000,200000000,100000000,'gps','HIGH',2000),
            (3,140000,140000000000,200000000,100001000,'gps','HIGH',140000),
            (5,280000,280000000000,200000000,100002000,'gps','HIGH',280000)""")
        db.execSQL("""INSERT INTO location_accepted_receipt
            (sample_id,source_event_id,source_signal_id,source_admission_ordinal,wal_integrity_identity,
            canonical_content_checksum,source_instance_id,registration_generation,source_sequence,delivery_identity,
            delivery_unit_index,delivery_unit_count,writer_id,writer_version,configuration_revision,
            physical_configuration_fingerprint,authorization_revision,authorization_fingerprint,clock_domain_id,
            boot_id,observed_elapsed_realtime_nanos,received_elapsed_realtime_nanos,observed_wall_time_ms,
            wall_time_uncertainty_ms,collected_data_epoch)
            SELECT id,'event:' || id,'signal:' || id,id,'integrity','checksum','gps-instance',1,id,'delivery:' || id,
            0,1,'location',1,1,'configuration',1,'authorization','clock','boot',elapsed_realtime_nanos,
            elapsed_realtime_nanos,time_ms,0,0 FROM location_sample""")
        db.execSQL("""INSERT INTO location_sample_purpose_authority
            (sample_id,purpose,authority_id,source_policy_revision,consent_epoch,effective_from_elapsed_nanos,
            effective_until_elapsed_nanos,logical_tracking_id,service_run_id,session_segment_id,scope_deletion_generation)
            SELECT id,'SESSION_CAPTURE','run',1,1,1,300000000000,'session','run',1,0 FROM location_sample""")
        db.execSQL("""INSERT INTO source_event_wal
            (event_id,logical_tracking_id,service_run_id,source_kind,source_instance_id,registration_generation,
            authorization_purpose_eligibility_mask,source_sequence,plan_attribution,clock_domain_id,
            observed_elapsed_nanos,received_elapsed_nanos,captured_collected_data_epoch,acquired_at_ms,
            quality_flags,payload_version,payload,payload_checksum,created_at_ms)
            VALUES ('event:2','session','run',?,'gps-instance',1,?,2,0,'clock',60000000000,60000000000,0,60000,0,1,X'01','checksum',60000),
            ('event:4','session','run',?,'gps-instance',1,?,4,0,'clock',200000000000,200000000000,0,200000,0,1,X'01','checksum',200000)""",
            arrayOf<Any>(SourceDestinationOwnerEntity.SOURCE_LOCATION, SourceBrokerPurpose.MASK_SESSION_CAPTURE,
                SourceDestinationOwnerEntity.SOURCE_LOCATION, SourceBrokerPurpose.MASK_SESSION_CAPTURE))
        db.execSQL("""INSERT INTO location_observation_decision
            (observation_source_event_id,decision,reason,decision_version,writer_projection_id,
            writer_projection_version,writer_binding_generation,writer_owner_generation,source_signal_id,
            clock_domain_id,decided_at_ms)
            SELECT event_id,?,CASE source_sequence WHEN 2 THEN ? ELSE 'CURATED_LOCATION_TELEPORT_CANDIDATE' END,
            1,?,1,1,1,'decision:' || event_id,clock_domain_id,acquired_at_ms FROM source_event_wal""",
            arrayOf(LocationObservationDecision.REJECTED, LocationObservationDecision.CURATED_DUPLICATE_REASON,
                SourceDestinationOwnerEntity.LOCATION_CANONICAL_HANDOFF_PROJECTION_ID))
    }

    private fun openV30() = openSchema(30)

    private fun openSchema(version: Int) = FrameworkSQLiteOpenHelperFactory().create(
        SupportSQLiteOpenHelper.Configuration.builder(context).name(NAME)
            .callback(object : SupportSQLiteOpenHelper.Callback(version) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    val relative = "schemas/com.adsamcik.tracker.shared.base.database.AppDatabase/${version}.json"
                    val schema = sequenceOf(File(relative), File("core/base/$relative")).first(File::isFile)
                    val definition = JSONObject(schema.readText()).getJSONObject("database")
                    val tables = definition.getJSONArray("entities")
                    for (index in 0 until tables.length()) {
                        val table = tables.getJSONObject(index)
                        val name = table.getString("tableName")
                        db.execSQL(table.getString("createSql").replace("${'$'}{TABLE_NAME}", name))
                        val indices = table.optJSONArray("indices") ?: continue
                        for (item in 0 until indices.length()) db.execSQL(indices.getJSONObject(item)
                            .getString("createSql").replace("${'$'}{TABLE_NAME}", name))
                    }
                    val setup = definition.getJSONArray("setupQueries")
                    val views = definition.optJSONArray("views")
                    if (views != null) {
                        for (index in 0 until views.length()) {
                            val view = views.getJSONObject(index)
                            db.execSQL(view.getString("createSql").replace("${'$'}{VIEW_NAME}", view.getString("viewName")))
                        }
                    }
                    for (index in 0 until setup.length()) db.execSQL(setup.getString(index))
                    TrackingOwnerValidationRoomCallback.onCreate(db)
                    FinalV28SchemaAssemblyRoomCallback.onCreate(db)
                    RadioObservationChildRoomCallback.onCreate(db)
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                    error("The fixture creates only the unchanged v30 input")
            }).build(),
    )

    private companion object { const val NAME = "source-replay-index-v30-v31.db" }
}
