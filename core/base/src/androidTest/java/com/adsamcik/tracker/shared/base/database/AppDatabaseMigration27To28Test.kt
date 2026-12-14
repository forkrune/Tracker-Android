package com.adsamcik.tracker.shared.base.database

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.adsamcik.tracker.shared.base.database.data.LEGACY_V27_UNATTRIBUTED_SERVICE_RUN_ID
import com.adsamcik.tracker.shared.base.database.data.AmbientStepsFactIntegrity
import com.adsamcik.tracker.shared.base.database.data.AmbientStepsFactRevisionEntity
import com.adsamcik.tracker.shared.base.database.data.AmbientStepsImportCursorEntity
import com.adsamcik.tracker.shared.base.database.data.AmbientStepsImportAuthorityTransitionEntity
import com.adsamcik.tracker.shared.base.database.data.AmbientStepsImportAuthorityTransitionIntegrity
import com.adsamcik.tracker.shared.base.database.data.AmbientStepsImportGapEntity
import com.adsamcik.tracker.shared.base.database.data.AmbientStepsImportGapIntegrity
import com.adsamcik.tracker.shared.base.database.data.AmbientStepsRetentionAuthorityEntity
import com.adsamcik.tracker.shared.base.database.data.AmbientStepsRetentionAuthorityIntegrity
import com.adsamcik.tracker.shared.base.database.data.LegacyV27ProjectionDrainEntity
import com.adsamcik.tracker.shared.base.database.data.ProviderRegistrationGenerationEntity
import com.adsamcik.tracker.shared.base.database.data.SessionSegment
import com.adsamcik.tracker.shared.base.database.data.SourceAuthorizationEntity
import com.adsamcik.tracker.shared.base.database.data.SourceBrokerAuthorization
import com.adsamcik.tracker.shared.base.database.data.SourceBrokerPurpose
import com.adsamcik.tracker.shared.base.database.data.SourceConsentEpochEntity
import com.adsamcik.tracker.shared.base.database.data.SourceDemandEntity
import com.adsamcik.tracker.shared.base.database.data.SourceEventWalEntity
import com.adsamcik.tracker.shared.base.database.data.SourcePolicyEntity
import com.adsamcik.tracker.shared.base.database.data.SourceProviderPurposeScope
import com.adsamcik.tracker.shared.base.database.data.SourceDeletionFenceEntity
import com.adsamcik.tracker.shared.base.database.data.SourceDestinationOwnerEntity
import com.adsamcik.tracker.shared.base.database.data.SourceCallerAcceptedAuthorityEffectChecksum
import com.adsamcik.tracker.shared.base.database.data.SourceCallerAcceptedAuthorityEntity
import com.adsamcik.tracker.shared.base.database.data.SourceServiceRunEntity
import com.adsamcik.tracker.shared.base.database.data.StepFactRevisionEntity
import com.adsamcik.tracker.shared.base.database.data.StepFactRevisionIntegrity
import com.adsamcik.tracker.shared.base.database.data.ImportedPressureDeletionGenerationEntity
import com.adsamcik.tracker.shared.base.database.data.ImportedPressureEntryDeletionEntity
import com.adsamcik.tracker.shared.base.database.data.ImportedPressureEntryRevisionEntity
import com.adsamcik.tracker.shared.base.database.data.ImportedPressureIdentityFenceEntity
import com.adsamcik.tracker.shared.base.database.data.ImportedPressureReceiptEntity
import com.adsamcik.tracker.shared.base.database.data.ImportedPressureRunEntity
import com.adsamcik.tracker.shared.base.database.data.ImportedPressureWindowEntity
import com.adsamcik.tracker.shared.base.database.data.PressureFactRevisionEntity
import com.adsamcik.tracker.shared.base.database.steps.imported.ImportedStepsAdmissionRows
import com.adsamcik.tracker.shared.model.SegmentSource
import com.adsamcik.tracker.shared.model.pressure.portable.PortablePressureAvailability
import com.adsamcik.tracker.shared.model.pressure.portable.PortablePressureCoverage
import com.adsamcik.tracker.shared.model.pressure.portable.PortablePressureEntryV1
import com.adsamcik.tracker.shared.model.pressure.portable.PortablePressureOpaqueIdentity
import com.adsamcik.tracker.shared.model.pressure.portable.PortablePressureRunV1
import com.adsamcik.tracker.shared.model.pressure.portable.PortablePressureSensorAccuracy
import com.adsamcik.tracker.shared.model.pressure.portable.PortablePressureWindowClosure
import com.adsamcik.tracker.shared.model.pressure.portable.PortablePressureWindowQualification
import com.adsamcik.tracker.shared.model.pressure.portable.PortablePressureWindowV1
import com.adsamcik.tracker.shared.model.steps.portable.PortableStepsCaptureCoverage
import com.adsamcik.tracker.shared.model.steps.portable.PortableStepsCompletenessV1
import com.adsamcik.tracker.shared.model.steps.portable.PortableStepsDeletionScopeDigest
import com.adsamcik.tracker.shared.model.steps.portable.PortableStepsEntryV1
import com.adsamcik.tracker.shared.model.steps.portable.PortableStepsFactCoverage
import com.adsamcik.tracker.shared.model.steps.portable.PortableStepsFactV1
import com.adsamcik.tracker.shared.model.steps.portable.PortableStepsManifestV1
import com.adsamcik.tracker.shared.model.steps.portable.PortableStepsOpaqueIdentity
import com.adsamcik.tracker.shared.model.steps.portable.PortableStepsProviderCoverage
import com.adsamcik.tracker.shared.model.steps.portable.PortableStepsRunV1
import com.adsamcik.tracker.shared.model.steps.portable.PortableStepsSessionMode
import com.adsamcik.tracker.sqlite.runtime.SQLiteXSupportSQLiteOpenHelperFactory
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Validates v27 data semantics through migration, a production Room reopen, and full deletion. */
@RunWith(AndroidJUnit4::class)
class AppDatabaseMigration27To28Test {
	@get:Rule
	val helper = MigrationTestHelper(
		InstrumentationRegistry.getInstrumentation(),
		AppDatabase::class.java,
		emptyList(),
		FrameworkSQLiteOpenHelperFactory(),
	)

	private val context: Context
		get() = InstrumentationRegistry.getInstrumentation().targetContext

	@Before
	fun deleteDatabaseBeforeTest() {
		context.deleteDatabase(TEST_DATABASE)
		context.deleteDatabase(UNSUPPORTED_PROJECTION_TEST_DATABASE)
		context.deleteDatabase(PRUNED_WAL_TEST_DATABASE)
		context.deleteDatabase(OUTBOX_ONLY_TEST_DATABASE)
		context.deleteDatabase(OUTBOX_BOUNDARY_TEST_DATABASE)
		context.deleteDatabase(EVENT_FRAME_CHECKPOINT_TEST_DATABASE)
		context.deleteDatabase(EVENT_FRAME_ACTIVATION_TEST_DATABASE)
		context.deleteDatabase(PRESERVED_FAILURE_TEST_DATABASE)
	}

	@After
	fun deleteDatabaseAfterTest() {
		context.deleteDatabase(TEST_DATABASE)
		context.deleteDatabase(UNSUPPORTED_PROJECTION_TEST_DATABASE)
		context.deleteDatabase(PRUNED_WAL_TEST_DATABASE)
		context.deleteDatabase(OUTBOX_ONLY_TEST_DATABASE)
		context.deleteDatabase(OUTBOX_BOUNDARY_TEST_DATABASE)
		context.deleteDatabase(EVENT_FRAME_CHECKPOINT_TEST_DATABASE)
		context.deleteDatabase(EVENT_FRAME_ACTIVATION_TEST_DATABASE)
		context.deleteDatabase(PRESERVED_FAILURE_TEST_DATABASE)
	}

	@Test
	fun qualityProfileColumnsAreAdditiveAndLegacyDefaultsRemainPassive() {
		helper.createDatabase(TEST_DATABASE, 27).use { PopulatedV27Fixture.seed(it) }
		helper.runMigrationsAndValidate(TEST_DATABASE, 28, true, MIGRATION_27_28).use { database ->
			listOf("location_accepted_receipt", "location_sample_purpose_authority", "ambient_location_retention_authority").forEach { table ->
				database.query("SELECT COUNT(*) FROM $table").use {
					assertTrue(it.moveToFirst())
					assertEquals(0L, it.getLong(0))
				}
			}
            database.query("SELECT balance_profile_version FROM acquisition_plan_revision").close()
            database.query("SELECT requested_balance_level, focus_requested FROM source_desired_plan").close()

			database.execSQL(
				"""INSERT INTO source_policy (
					policy_revision, source_kind, enabled, qos_code,
					location_min_time_seconds, location_min_distance_meters, location_required_accuracy_meters,
					capture_persistence_eligible, control_persistence_eligible, ambient_persistence_eligible,
					capture_consent_epoch, control_consent_epoch, ambient_consent_epoch,
					effective_boot_id, effective_elapsed_realtime_nanos, effective_wall_time_ms, change_reason
				) VALUES (1, 1, 1, 2, 17, 42, 50, 1, 0, 1, 1, NULL, 1, 'boot', 0, 1, 'legacy')""",
			)
			database.query("SELECT balance_profile_version, balance_level, location_background_mode, location_motion_assistance_enabled, location_min_time_seconds, overall_balance_level, source_balance_override FROM source_policy").use {
				assertTrue(it.moveToFirst())
				assertTrue(it.isNull(0))
				assertTrue(it.isNull(1))
				assertTrue(it.isNull(2))
				assertEquals(0, it.getInt(3))
				assertEquals(17, it.getInt(4))
                assertTrue(it.isNull(5))
                assertTrue(it.isNull(6))
			}
		}
	}

	@Test
	// Keep the populated migration, production reads and both reopen/deletion checks in their real lifecycle
	// order.
	@Suppress("LongMethod")
	fun populatedV27MigrationIsInertQueryableAndDeletionSafeAcrossReopen() {
		helper.createDatabase(TEST_DATABASE, 27).use { database ->
			PopulatedV27Fixture.seed(database)
			seedV27Quarantine(database)
		}

		helper.runMigrationsAndValidate(TEST_DATABASE, 28, true, MIGRATION_27_28).use { database ->
			assertMigrationState(database)
			assertFinalV28SchemaAssemblyMarker(database)
		}

		openProductionDatabase().let { database ->
			try {
				runBlocking {
					assertProductionQueriesPreserveV27Facts(database)
					assertFailClosedAuthorityAndNoGhostRuntime(database)
					assertForeignKeysEnabled(database)
					seedMigratedStepFactRevision(database)
					seedMigratedAmbientStepsImportState(database)
					seedMigratedPressureFactRevision(database)
					seedMigratedDeletionFence(database)
					seedSourceCallerAuthorities(database)
					assertEquals(1L, database.stepFactRevisionDao().countAll())
					assertEquals(1L, database.ambientStepsFactRevisionDao().countAll())
					assertEquals(1L, database.ambientStepsImportStateDao().countCursors())
					assertEquals(1L, database.ambientStepsImportStateDao().countGaps())
					assertEquals(1L, database.ambientStepsImportStateDao().countAuthorityTransitions())
					assertEquals(1L, database.pressureFactRevisionDao().count())
					assertEquals(1L, database.sourceDeletionFenceDao().countAll())
					assertEquals(1, database.sourceCallerAuthorityDao().rows("valid-active").size)
					assertEquals(1, database.sourceCallerAuthorityDao().rows("malformed-active").size)
				}
			} finally {
				database.close()
			}
		}

		// Cursor, gap and authority-split evidence must survive a real close/reopen before clear.
		openProductionDatabase().let { database ->
			try {
				runBlocking {
					assertEquals(1L, database.ambientStepsImportStateDao().countCursors())
					assertEquals(1L, database.ambientStepsImportStateDao().countGaps())
					assertEquals(1L, database.ambientStepsImportStateDao().countAuthorityTransitions())
					AppDatabase.deleteAllCollectedData(
						database = database,
						collectedDataEpoch = 8,
						retainedFromMs = null,
						updatedAtMs = PopulatedV27Fixture.END_MS + 1,
					)
					assertCollectedRowsDeleted(database)
					assertTrue(database.sourceCallerAuthorityDao().rows("valid-active").isEmpty())
					assertTrue(database.sourceCallerAuthorityDao().rows("malformed-active").isEmpty())
				}
			} finally {
				database.close()
			}
		}

		// A second reopen proves deletion cannot resurrect any collected or continuity state.
		openProductionDatabase().let { database ->
			try {
				runBlocking {
					assertCollectedRowsDeleted(database)
					assertTrue(database.sourceCallerAuthorityDao().rows("valid-active").isEmpty())
					assertTrue(database.sourceCallerAuthorityDao().rows("malformed-active").isEmpty())
					assertNull(database.sourceSessionDao().activeSession())
					assertNull(database.trackerRunDao().getActiveRun())
				}

			} finally {
				database.close()
			}
		}
	}

	@Test
	// Keep the migrated legacy Steps WAL and all zero-mask/no-invented-authority assertions together.
	@Suppress("LongMethod")
	fun migratedV27StepsWalRetainsZeroMaskWithoutFabricatedV28Authority() {
		helper.createDatabase(TEST_DATABASE, 27).use { database ->
			PopulatedV27Fixture.seed(database)
			PopulatedV27Fixture.seedStepsWal(database)
		}

		helper.runMigrationsAndValidate(TEST_DATABASE, 28, true, MIGRATION_27_28).use { database ->
			assertFinalV28SchemaAssemblyMarker(database)
			database.query(
				"SELECT authorization_purpose_eligibility_mask, authorization_revision, " +
					"authorization_fingerprint, physical_configuration_fingerprint, " +
					"source_policy_revision, capture_consent_epoch, session_manifest_revision, " +
					"lifecycle_lease_generation, payload_version, integrity_identity " +
					"FROM source_event_wal WHERE event_id = ?",
				arrayOf(PopulatedV27Fixture.STEPS_WAL_EVENT_ID),
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals(0L, cursor.getLong(0))
				assertTrue(cursor.isNull(1))
				assertTrue(cursor.isNull(2))
				assertTrue(cursor.isNull(3))
				assertTrue(cursor.isNull(4))
				assertTrue(cursor.isNull(5))
				assertTrue(cursor.isNull(6))
				assertTrue(cursor.isNull(7))
				assertEquals(1L, cursor.getLong(8))
				assertEquals(SourceEventWalEntity.LEGACY_PENDING_CHECKSUM, cursor.getString(9))
				assertFalse(cursor.moveToNext())
			}
			database.query(
				"SELECT source_schema_version, contract_version, cutoff_admission_ordinal, " +
					"status FROM legacy_v27_projection_drain WHERE id = 1",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals(27L, cursor.getLong(0))
				assertEquals(1L, cursor.getLong(1))
				assertEquals(2L, cursor.getLong(2))
				assertEquals(LegacyV27ProjectionDrainEntity.STATUS_PENDING, cursor.getString(3))
				assertFalse(cursor.moveToNext())
			}
			database.query(
				"SELECT state, completed_at_ms, completion_reason, runtime_acknowledgement, " +
					"runtime_failure_code, run_revision, boot_id, lease_generation, " +
					"presentation_acknowledgement FROM source_service_run WHERE service_run_id = ?",
				arrayOf(PopulatedV27Fixture.SERVICE_RUN_ID),
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals("FINALIZED", cursor.getString(0))
				assertTrue(cursor.isNull(1))
				assertEquals(V28_MIGRATION_INTERRUPTION_REASON, cursor.getString(2))
				assertEquals("TERMINAL_FAILURE", cursor.getString(3))
				assertEquals(V28_MIGRATION_INTERRUPTION_REASON, cursor.getString(4))
				assertEquals(1L, cursor.getLong(5))
				assertEquals("LEGACY_UNKNOWN", cursor.getString(6))
				assertEquals(0L, cursor.getLong(7))
				assertEquals(
					SourceServiceRunEntity.PRESENTATION_LEGACY_UNVERIFIABLE,
					cursor.getString(8),
				)
				assertFalse(cursor.moveToNext())
			}
			database.query(
				"SELECT COUNT(*) FROM steps_count_domain_owner_revision",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals(0L, cursor.getLong(0))
			}
		}
	}

	@Test
	fun pendingMigratedV27StepsWalCanBeDeletedByExactFullClearBeforeDrain() {
		helper.createDatabase(TEST_DATABASE, 27).use { database ->
			PopulatedV27Fixture.seed(database)
			PopulatedV27Fixture.seedStepsWal(database)
		}
		helper.runMigrationsAndValidate(TEST_DATABASE, 28, true, MIGRATION_27_28).close()

		openProductionDatabase().let { database ->
			try {
				runBlocking {
					assertNotNull(
						database.sourceEventWalDao()
							.getByEventId(PopulatedV27Fixture.STEPS_WAL_EVENT_ID),
					)
					assertEquals(
						LegacyV27ProjectionDrainEntity.STATUS_PENDING,
						database.legacyV27ProjectionDrainDao().get()?.status,
					)

					AppDatabase.deleteAllCollectedData(
						database = database,
						operationId = "pending-v27-steps-full-clear",
						collectedDataEpoch = 8L,
						retainedFromMs = null,
						updatedAtMs = PopulatedV27Fixture.END_MS + 1L,
					)

					assertNull(
						database.sourceEventWalDao()
							.getByEventId(PopulatedV27Fixture.STEPS_WAL_EVENT_ID),
					)
					assertNull(database.legacyV27ProjectionDrainDao().get())
					assertTrue(database.legacyV27ProjectionDrainDao().targets().isEmpty())
					assertEquals(
						8L,
						database.sourceEvidenceStateDao().get()?.collectedDataEpoch,
					)
				}
			} finally {
				database.close()
			}
		}
	}

	private suspend fun seedSourceCallerAuthorities(database: AppDatabase) {
		val valid = SourceCallerAcceptedAuthorityEntity(
			reference = "valid-active",
			formatVersion = SourceCallerAcceptedAuthorityEntity.FORMAT_VERSION,
			origin = "MANUAL",
			acceptedPurpose = "SESSION_CAPTURE",
			sourceKind = 1,
			purpose = "SESSION_CAPTURE",
			policyRevision = 1L,
			consentEpoch = 1L,
			collectedDataEpoch = 7L,
			rolloutRevision = 1L,
			executionRevision = 1L,
			ownerCasToken = "owner",
			logicalTrackingId = null,
			manifestRevision = null,
			status = SourceCallerAcceptedAuthorityEntity.STATUS_ACTIVE,
			createdAtMs = 1L,
			retiredAtMs = null,
			retireReason = null,
			effectChecksum = "pending",
		)
		val malformed = valid.copy(
			reference = "malformed-active",
			ownerCasToken = "",
			effectChecksum = "pending",
		)
		database.sourceCallerAuthorityDao().insert(
			SourceCallerAcceptedAuthorityEffectChecksum.seal(listOf(valid)) +
				SourceCallerAcceptedAuthorityEffectChecksum.seal(listOf(malformed)),
		)
	}

	private fun assertFinalV28SchemaAssemblyMarker(database: SupportSQLiteDatabase) {
		database.query(
			"SELECT identity_hash FROM room_master_table WHERE id = ?",
			arrayOf(FINAL_V28_MARKER_ID),
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals(FINAL_V28_ASSEMBLY_ID, cursor.getString(0))
			assertFalse(cursor.moveToNext())
		}
	}

	@Test
	@Suppress("LongMethod") // One populated migration and close/reopen verifies the origin storage contract.
	fun portableOriginStorageSurvivesMigratedReopenWithoutInventingLocalRuntime() {
		helper.createDatabase(TEST_DATABASE, 27).use { database ->
			PopulatedV27Fixture.seed(database)
			seedV27Quarantine(database)
		}
		helper.runMigrationsAndValidate(TEST_DATABASE, 28, true, MIGRATION_27_28).use { database ->
			assertMigrationState(database)
		}
		val product = portableStepsMigrationEntry()
		val portableRun = product.runs.single()
		val entry = ImportedStepsAdmissionRows.entry(product, epoch = 7L, ownerGeneration = 2L)
		val entryIdentity = entry.identity
		val runIdentity = portableRun.identity.value
		val manifests = ImportedStepsAdmissionRows.manifests(portableRun)
		val appliedAtMs = product.endTimeMs + 1L
		val facts = portableRun.facts.map { ImportedStepsAdmissionRows.fact(entry, portableRun, it, appliedAtMs) }
		val segment = SessionSegment(
			startTimeMs = portableRun.startTimeMs,
			endTimeMs = portableRun.endTimeMs,
			distanceM = 0f,
			steps = null,
			primaryActivity = null,
			activityConfidence = null,
			sampleCount = 0,
			source = SegmentSource.PORTABLE_STEPS_IMPORT,
			inferenceVersion = null,
			createdAt = appliedAtMs,
			hasDistanceAnomaly = false,
			logicalTrackingId = entryIdentity,
			serviceRunId = runIdentity,
		)
		val run = withProductionDatabase { database ->
			runBlocking {
				assertProductionQueriesPreserveV27Facts(database)
				val segmentId = database.sessionSegmentDao().insert(segment)
				val retainedRun = ImportedStepsAdmissionRows.run(entry, portableRun, segmentId)
				database.importedStepsDao().insertEntry(entry)
				database.importedStepsDao().insertRun(retainedRun)
				database.importedStepsDao().insertManifests(manifests)
				facts.forEach { assertTrue(database.stepFactRevisionDao().insert(it) != -1L) }
				retainedRun
			}
		}
		val segmentId = requireNotNull(run.sessionSegmentId)
		val clearedAtMs = PopulatedV27Fixture.END_MS + 1L
		withProductionDatabase { database ->
			runBlocking {
				assertEquals(entry, database.importedStepsDao().entry(entryIdentity))
				assertEquals(run, database.importedStepsDao().run(runIdentity))
				assertEquals(manifests, database.importedStepsDao().manifests(runIdentity))
				assertEquals(segment.copy(id = segmentId), database.sessionSegmentDao().getById(segmentId))
				facts.forEach { expected ->
					val actual = requireNotNull(database.stepFactRevisionDao().latest(
						expected.writerProjectionId, expected.writerProjectionVersion, expected.logicalFactId,
					))
					assertEquals(expected, actual)
					assertTrue(StepFactRevisionIntegrity.hasValidPortableImportFact(actual))
					assertFalse(StepFactRevisionIntegrity.hasValidCanonicalLiveWalFact(actual))
				}
				assertNull(database.sourceSessionDao().session(entryIdentity))
				assertNull(database.sourceSessionDao().serviceRun(runIdentity))
				assertFailClosedAuthorityAndNoGhostRuntime(database)
				AppDatabase.deleteAllCollectedData(database, 8L, null, clearedAtMs)
			}
		}
		withProductionDatabase { database ->
			runBlocking {
				assertNull(database.importedStepsDao().entry(entryIdentity))
				assertNull(database.importedStepsDao().run(runIdentity))
				assertTrue(database.importedStepsDao().manifests(runIdentity).isEmpty())
				assertNull(database.sessionSegmentDao().getById(segmentId))
				assertEquals(
					SourceDeletionFenceEntity.createForOriginalRunDigest(
						SourceDestinationOwnerEntity.SOURCE_STEPS,
						StepFactRevisionEntity.PURPOSE_SESSION_CAPTURE,
						run.deletionScopeDigest,
						1L,
						8L,
						clearedAtMs,
					),
					database.sourceDeletionFenceDao().get(
						SourceDestinationOwnerEntity.SOURCE_STEPS,
						StepFactRevisionEntity.PURPOSE_SESSION_CAPTURE,
						SourceDeletionFenceEntity.SCOPE_LOGICAL_SERVICE_RUN,
						run.deletionScopeDigest,
					),
				)
				assertCollectedRowsDeleted(database)
			}
		}
	}

	@Test
	// Keep imported Pressure data and deletion lineage through migration, reopen and full-clear reopen
	// assertions together.
	@Suppress("LongMethod")
	fun portablePressureOriginSurvivesMigratedReopenWithoutInventingLiveAuthority() {
		helper.createDatabase(TEST_DATABASE, 27).use { database ->
			PopulatedV27Fixture.seed(database)
			seedV27Quarantine(database)
		}
		helper.runMigrationsAndValidate(TEST_DATABASE, 28, true, MIGRATION_27_28).use { database ->
			assertMigrationState(database)
		}
		val entryIdentity = "sha256:${"7".repeat(64)}"
		val runIdentity = "sha256:${"8".repeat(64)}"
		val startTimeMs = PopulatedV27Fixture.START_MS - 20_000L
		val endTimeMs = startTimeMs + 10L
		val receivedAtMs = endTimeMs + 10L
		val portableWindow = portablePressureMigrationWindow(startTimeMs)
		val portableRun = PortablePressureRunV1(
			PortablePressureOpaqueIdentity(runIdentity), startTimeMs, endTimeMs,
			capturedForWholeRun = true,
			availability = PortablePressureAvailability.RETAINED,
			coverage = PortablePressureCoverage.COMPLETE,
			retentionLoss = false,
			windows = listOf(portableWindow),
		)
		val portableEntry = PortablePressureEntryV1.create(
			PortablePressureOpaqueIdentity(entryIdentity), startTimeMs, endTimeMs, listOf(portableRun),
		)
		val entry = ImportedPressureEntryRevisionEntity(
			entryIdentity, 1L, null, portableEntry.contentChecksum.value,
			ImportedPressureEntryRevisionEntity.SOURCE_FORMAT,
			ImportedPressureEntryRevisionEntity.SOURCE_SCHEMA_VERSION,
			startTimeMs, endTimeMs, 7L, "job-pressure", "entry-pressure", "pressure.trackerpressure", receivedAtMs,
		)
		val run = ImportedPressureRunEntity(
			entryIdentity, 1L, runIdentity, startTimeMs, endTimeMs, portableRun.capturedForWholeRun,
			portableRun.availability.name, portableRun.coverage.name, portableRun.retentionLoss, 7L, 0L,
		)
		val window = portableWindow.toMigrationWindow(entry, run)
		val deletedEntryIdentity = "sha256:${"b".repeat(64)}"
		val deletedRunIdentity = "sha256:${"c".repeat(64)}"
		val generation = ImportedPressureDeletionGenerationEntity.create(
			deletedRunIdentity,
			7L,
			1L,
			receivedAtMs + 10L,
		)
		val identityFences = listOf(
			ImportedPressureIdentityFenceEntity.create(
				deletedEntryIdentity,
				ImportedPressureIdentityFenceEntity.ENTRY,
				deletedEntryIdentity,
				null,
				7L,
				receivedAtMs + 15L,
				ImportedPressureIdentityFenceEntity.REASON_SELECTED_DELETE,
			),
			ImportedPressureIdentityFenceEntity.create(
				deletedRunIdentity,
				ImportedPressureIdentityFenceEntity.RUN,
				deletedEntryIdentity,
				deletedRunIdentity,
				7L,
				receivedAtMs + 15L,
				ImportedPressureIdentityFenceEntity.REASON_SELECTED_DELETE,
			),
		)
		val entryDeletion = ImportedPressureEntryDeletionEntity.create(
			deletedEntryIdentity,
			7L,
			2L,
			receivedAtMs + 15L,
			listOf(generation),
			identityFences,
		)
		val receipt = ImportedPressureReceiptEntity(
			entry.importJobId, entry.importEntryKey, entry.importSourceName, entry.receivedAtMs,
			entry.identity, entry.importRevision, entry.contentChecksum, entry.collectedDataEpoch,
		)
		val alternateReceipt = receipt.copy(importJobId = "job-pressure-copy", receivedAtMs = receivedAtMs + 5L)
		withProductionDatabase { database ->
			runBlocking {
				seedMigratedDeletionFence(database)
				database.importedPressureDao().insertEntryRevision(entry)
				database.importedPressureDao().insertRun(run)
				database.importedPressureDao().insertWindow(window)
				database.importedPressureDao().insertReceipt(receipt)
				database.importedPressureDao().insertReceipt(alternateReceipt)
				database.importedPressureDao().insertIdentityFences(identityFences)
				database.importedPressureDao().insertDeletionGeneration(generation)
				database.importedPressureDao().insertEntryDeletion(entryDeletion)
			}
		}
		withProductionDatabase { database ->
			runBlocking {
				assertEquals(entry, database.importedPressureDao().entryRevision(entryIdentity, 1L))
				assertEquals(listOf(run), database.importedPressureDao().runs(entryIdentity, 1L))
				assertEquals(
					listOf(window),
					database.importedPressureDao().windows(entryIdentity, 1L, runIdentity),
				)
				assertEquals(
					generation,
					database.importedPressureDao().deletionGeneration(deletedRunIdentity),
				)
				assertEquals(
					entryDeletion,
					database.importedPressureDao().entryDeletion(deletedEntryIdentity),
				)
				assertEquals(
					receipt,
					database.importedPressureDao().receipt("job-pressure", "entry-pressure"),
				)
				assertEquals(
					alternateReceipt,
					database.importedPressureDao().receipt("job-pressure-copy", "entry-pressure"),
				)
				assertNull(database.sourceSessionDao().session(entryIdentity))
				assertNull(database.sourceSessionDao().serviceRun(runIdentity))
				AppDatabase.deleteAllCollectedData(database, 8L, null, PopulatedV27Fixture.END_MS + 1L)
			}
		}
		withProductionDatabase { database ->
			runBlocking {
				assertNull(database.importedPressureDao().latestEntryRevision(entryIdentity))
				assertNull(database.importedPressureDao().receipt("job-pressure", "entry-pressure"))
				assertNull(database.importedPressureDao().receipt("job-pressure-copy", "entry-pressure"))
				val clearedIdentityFences = database.importedPressureDao().identityFencesForEntry(entryIdentity, 4)
				assertEquals(
					setOf(entryIdentity, runIdentity, window.identity),
					clearedIdentityFences.map { it.protectedIdentity }.toSet(),
				)
				assertTrue(clearedIdentityFences.all {
					it.fenceReason == ImportedPressureIdentityFenceEntity.REASON_FULL_CLEAR
				})
				assertEquals(
					generation,
					database.importedPressureDao().deletionGeneration(deletedRunIdentity),
				)
				assertEquals(
					entryDeletion,
					database.importedPressureDao().entryDeletion(deletedEntryIdentity),
				)
				assertEquals(
					identityFences.toSet(),
					database.importedPressureDao()
						.identityFencesForEntry(deletedEntryIdentity, 3)
						.toSet(),
				)
				assertCollectedRowsDeleted(database)
			}
		}
	}

	private fun portablePressureMigrationWindow(startTimeMs: Long) = PortablePressureWindowV1.create(
		identity = PortablePressureOpaqueIdentity("sha256:${"9".repeat(64)}"),
		intervalStartTimeMs = startTimeMs,
		intervalEndTimeMs = startTimeMs,
		wallTimeUncertaintyMs = 2L,
		observedDurationNanos = 0L,
		sampleCount = 1,
		expectedSampleCount = 1,
		meanHectopascals = 1_000.0,
		sumSquaredDeviations = 0.0,
		minimumHectopascals = 1_000f,
		maximumHectopascals = 1_000f,
		firstHectopascals = 1_000f,
		latestHectopascals = 1_000f,
		slopeHectopascalsPerSecond = null,
		rSquared = null,
		sensorAccuracy = PortablePressureSensorAccuracy.HIGH,
		effectiveSamplePeriodMicros = 1_000,
		effectiveMaximumReportLatencyMicros = 0,
		targetWindowDurationNanos = 1_000_000L,
		maximumInterSampleGapNanos = 0L,
		closure = PortablePressureWindowClosure.TARGET_ELAPSED,
		qualification = PortablePressureWindowQualification.COMPLETE,
		sourceQualityFlags = 0L,
		sourceQualityConfidence = 1f,
		zoneId = "UTC",
	)

	private fun PortablePressureWindowV1.toMigrationWindow(
		entry: ImportedPressureEntryRevisionEntity,
		run: ImportedPressureRunEntity,
	) = ImportedPressureWindowEntity(
		entry.identity, entry.importRevision, run.identity, identity.value, contentChecksum.value,
		intervalStartTimeMs, intervalEndTimeMs, wallTimeUncertaintyMs, observedDurationNanos,
		sampleCount, expectedSampleCount, meanHectopascals, sumSquaredDeviations,
		minimumHectopascals, maximumHectopascals, firstHectopascals, latestHectopascals,
		slopeHectopascalsPerSecond, rSquared, sensorAccuracy.name, effectiveSamplePeriodMicros,
		effectiveMaximumReportLatencyMicros, targetWindowDurationNanos, maximumInterSampleGapNanos,
		closure.name, qualification.name, sourceQualityFlags, sourceQualityConfidence, zoneId,
	)

	private fun seedV27Quarantine(database: SupportSQLiteDatabase) {
		database.execSQL(
			"INSERT INTO quarantined_signal " +
				"(source_pending_id, signal_id, session_id, envelope_version, " +
				"payload_checksum, signal_json, created_at, delivery_attempt_count, " +
				"failure_reason, failure_detail, quarantined_at) VALUES " +
				"(7001, 'v27-quarantine', 1, 1, NULL, '{}', 1234, 1, " +
				"'test', NULL, 5678)",
		)
	}

	private fun <T> withProductionDatabase(block: (AppDatabase) -> T): T {
		val database = openProductionDatabase()
		try {
			return block(database)
		} finally {
			database.close()
		}
	}

	private fun portableStepsMigrationEntry(): PortableStepsEntryV1 {
		val startTimeMs = PopulatedV27Fixture.START_MS - 20_000L
		val middleTimeMs = startTimeMs + 5_000L
		val endTimeMs = middleTimeMs + 5_000L
		val run = PortableStepsRunV1(
			identity = PortableStepsOpaqueIdentity("sha256:${"2".repeat(64)}"),
			deletionScopeDigest = PortableStepsDeletionScopeDigest("4".repeat(64)),
			startTimeMs = startTimeMs,
			endTimeMs = endTimeMs,
			storedZoneId = "Europe/Prague",
			manifests = listOf(PortableStepsManifestV1(1L, startTimeMs, 5L, 3L)),
			completeness = PortableStepsCompletenessV1(
				captureCoverage = PortableStepsCaptureCoverage.WHOLE_RUN,
				providerCoverage = PortableStepsProviderCoverage.PARTIAL,
				appDrainComplete = true,
				stopComplete = true,
				hasUnresolvedProviderRange = true,
			),
			facts = listOf(
				PortableStepsFactV1.create(
					PortableStepsOpaqueIdentity("sha256:${"5".repeat(64)}"),
					1L, startTimeMs, middleTimeMs, 0L, PortableStepsFactCoverage.COVERED, 0L,
				),
				PortableStepsFactV1.create(
					PortableStepsOpaqueIdentity("sha256:${"6".repeat(64)}"),
					1L, middleTimeMs, endTimeMs, 0L, PortableStepsFactCoverage.PARTIAL, null,
				),
			),
		)
		return PortableStepsEntryV1.create(
			PortableStepsOpaqueIdentity("sha256:${"1".repeat(64)}"),
			PortableStepsSessionMode.MANUAL,
			startTimeMs,
			endTimeMs,
			listOf(run),
		)
	}

	@Test
	fun nonterminalV27FailureEvidenceIsPreservedWhileRuntimeIsFenced() {
		helper.createDatabase(PRESERVED_FAILURE_TEST_DATABASE, 27).use { database ->
			PopulatedV27Fixture.seed(database)
			database.execSQL(
				"UPDATE logical_tracking_session SET failure_code = '$EXISTING_SESSION_FAILURE' " +
					"WHERE logical_tracking_id = '${PopulatedV27Fixture.LOGICAL_TRACKING_ID}'",
			)
			database.execSQL(
				"UPDATE source_service_run SET completion_reason = '$EXISTING_COMPLETION_REASON' " +
					"WHERE service_run_id = '${PopulatedV27Fixture.SERVICE_RUN_ID}'",
			)
		}

		helper.runMigrationsAndValidate(
			PRESERVED_FAILURE_TEST_DATABASE,
			28,
			true,
			MIGRATION_27_28,
		).use { database ->
			database.query(
				"SELECT state, failure_code FROM logical_tracking_session " +
					"WHERE logical_tracking_id = '${PopulatedV27Fixture.LOGICAL_TRACKING_ID}'",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals("FINALIZED", cursor.getString(0))
				assertEquals(EXISTING_SESSION_FAILURE, cursor.getString(1))
			}
			database.query(
				"SELECT state, completion_reason, runtime_failure_code FROM source_service_run " +
					"WHERE service_run_id = '${PopulatedV27Fixture.SERVICE_RUN_ID}'",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals("FINALIZED", cursor.getString(0))
				assertEquals(EXISTING_COMPLETION_REASON, cursor.getString(1))
				assertEquals(V28_MIGRATION_INTERRUPTION_REASON, cursor.getString(2))
			}
		}
	}

	@Test
	fun unexpectedV27ProjectionIsDurablyBlockedAndCannotRemainLive() {
		helper.createDatabase(UNSUPPORTED_PROJECTION_TEST_DATABASE, 27).use { database ->
			PopulatedV27Fixture.seed(database)
			database.execSQL(
				"INSERT INTO source_projection_registration " +
					"(projection_id, projection_version, activation_ordinal, retention_required, " +
					"status, created_at_ms) VALUES ('unknown-release-projection', 9, 1, 1, " +
					"'ACTIVE', ${PopulatedV27Fixture.START_MS})",
			)
			database.execSQL(
				"INSERT INTO source_projection_checkpoint " +
					"(projection_id, projection_version, contiguous_admission_ordinal, " +
					"state_version, updated_at_ms) VALUES ('unknown-release-projection', 9, 0, 1, " +
					"${PopulatedV27Fixture.START_MS})",
			)
		}

		helper.runMigrationsAndValidate(
			UNSUPPORTED_PROJECTION_TEST_DATABASE,
			28,
			true,
			MIGRATION_27_28,
		).use { database ->
			database.query(
				"SELECT status, failure_code FROM legacy_v27_projection_drain WHERE id = 1",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals("BLOCKED_UNSUPPORTED_TARGET", cursor.getString(0))
				assertEquals("UNSUPPORTED_LEGACY_PROJECTION", cursor.getString(1))
			}
			database.query(
				"SELECT disposition, failure_code FROM legacy_v27_projection_target " +
					"WHERE projection_id = 'unknown-release-projection' AND projection_version = 9",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals("BLOCKED_UNSUPPORTED", cursor.getString(0))
				assertEquals("UNSUPPORTED_LEGACY_PROJECTION", cursor.getString(1))
			}
			database.query(
				"SELECT status FROM source_projection_registration " +
					"WHERE projection_id = 'unknown-release-projection' AND projection_version = 9",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals("LEGACY_V27_PENDING", cursor.getString(0))
			}
		}
	}

	@Test
	fun prunedV27WalHighWatermarkStillFencesTheLiveGeneration() {
		helper.createDatabase(PRUNED_WAL_TEST_DATABASE, 27).use { database ->
			PopulatedV27Fixture.seed(database)
			database.execSQL("DELETE FROM source_projection_outbox")
			database.execSQL("DELETE FROM source_event_wal")
		}

		helper.runMigrationsAndValidate(
			PRUNED_WAL_TEST_DATABASE,
			28,
			true,
			MIGRATION_27_28,
		).use { database ->
			database.query(
				"SELECT cutoff_admission_ordinal, status FROM legacy_v27_projection_drain WHERE id = 1",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals(1L, cursor.getLong(0))
				assertEquals("NOT_REQUIRED", cursor.getString(1))
			}
			database.query(
				"SELECT deleted_source_event_high_water_ordinal " +
					"FROM source_evidence_state WHERE id = 1",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				// v27 history is fenced by the retained legacy cutoff until a v28 full deletion
				// atomically advances this independent deletion boundary.
				assertEquals(0L, cursor.getLong(0))
			}
			assertTableCount(database, "legacy_v27_projection_target", 0)
			database.query(
				"SELECT status FROM source_projection_registration " +
					"WHERE projection_id = 'location-domain' AND projection_version = 1",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals("LEGACY_V27_PENDING", cursor.getString(0))
			}
		}
	}

	@Test
	fun pendingV27OutboxWithoutWalStillRequiresSuppressionRecovery() {
		helper.createDatabase(OUTBOX_ONLY_TEST_DATABASE, 27).use { database ->
			PopulatedV27Fixture.seed(database)
			database.execSQL("DELETE FROM source_event_wal")
		}

		helper.runMigrationsAndValidate(
			OUTBOX_ONLY_TEST_DATABASE,
			28,
			true,
			MIGRATION_27_28,
		).use { database ->
			database.query(
				"SELECT cutoff_admission_ordinal, status FROM legacy_v27_projection_drain WHERE id = 1",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals(1L, cursor.getLong(0))
				assertEquals("PENDING", cursor.getString(1))
			}
			assertTableCount(database, "legacy_v27_projection_target", 4)
			database.query(
				"SELECT COUNT(*) FROM legacy_v27_projection_target " +
					"WHERE last_completed_ordinal < required_through_ordinal",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals(0L, cursor.getLong(0))
			}
			assertTableCount(database, "source_projection_outbox", 1)
		}
	}

	@Test
	fun pendingV27OutboxDefinesTheImmutableDrainBoundaryWithoutWalHistory() {
		helper.createDatabase(OUTBOX_BOUNDARY_TEST_DATABASE, 27).use { database ->
			PopulatedV27Fixture.seed(database)
			database.execSQL("DELETE FROM source_event_wal")
			database.execSQL("DELETE FROM sqlite_sequence WHERE name = 'source_event_wal'")
			database.execSQL(
				"UPDATE source_projection_outbox SET admission_ordinal = 7 " +
					"WHERE stable_id = 'v27-outbox'",
			)

			assertTableCount(database, "source_event_wal", 0)
			database.query(
				"SELECT seq FROM sqlite_sequence WHERE name = 'source_event_wal'",
			).use { cursor -> assertFalse(cursor.moveToFirst()) }
		}

		helper.runMigrationsAndValidate(
			OUTBOX_BOUNDARY_TEST_DATABASE,
			28,
			true,
			MIGRATION_27_28,
		).use { database ->
			database.query(
				"SELECT cutoff_admission_ordinal, status " +
					"FROM legacy_v27_projection_drain WHERE id = 1",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals(7L, cursor.getLong(0))
				assertEquals("PENDING", cursor.getString(1))
			}
			database.query(
				"SELECT required_through_ordinal FROM legacy_v27_projection_target " +
					"WHERE projection_id = 'location-domain' AND projection_version = 1",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals(7L, cursor.getLong(0))
			}
		}
	}

	@Test
	fun eventFrameDestinationRecoveryStartsAtTheRetainedFloorNotTheProjectionCheckpoint() {
		helper.createDatabase(EVENT_FRAME_CHECKPOINT_TEST_DATABASE, 27).use { database ->
			PopulatedV27Fixture.seed(database)
			database.execSQL(
				"INSERT INTO source_projection_registration " +
					"(projection_id, projection_version, activation_ordinal, retention_required, " +
					"status, created_at_ms) VALUES ('event-tracking-frame', 1, 1, 1, " +
					"'ACTIVE', ${PopulatedV27Fixture.START_MS})",
			)
			database.execSQL(
				"INSERT INTO source_projection_checkpoint " +
					"(projection_id, projection_version, contiguous_admission_ordinal, " +
					"state_version, updated_at_ms) VALUES ('event-tracking-frame', 1, 1, 1, " +
					"${PopulatedV27Fixture.START_MS})",
			)
		}

		helper.runMigrationsAndValidate(
			EVENT_FRAME_CHECKPOINT_TEST_DATABASE,
			28,
			true,
			MIGRATION_27_28,
		).use { database ->
			database.query(
				"SELECT initial_checkpoint_ordinal, last_completed_ordinal, " +
					"required_through_ordinal FROM legacy_v27_projection_target " +
					"WHERE projection_id = 'event-tracking-frame' AND projection_version = 1",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals(1L, cursor.getLong(0))
				assertEquals(0L, cursor.getLong(1))
				assertEquals(1L, cursor.getLong(2))
			}
		}
	}

	@Test
	fun eventFrameDestinationRecoveryNeverCrossesItsOriginalActivationBoundary() {
		helper.createDatabase(EVENT_FRAME_ACTIVATION_TEST_DATABASE, 27).use { database ->
			PopulatedV27Fixture.seed(database)
			database.execSQL(
				"INSERT INTO source_projection_registration " +
					"(projection_id, projection_version, activation_ordinal, retention_required, " +
					"status, created_at_ms) VALUES ('event-tracking-frame', 1, 2, 1, " +
					"'ACTIVE', ${PopulatedV27Fixture.START_MS})",
			)
		}

		helper.runMigrationsAndValidate(
			EVENT_FRAME_ACTIVATION_TEST_DATABASE,
			28,
			true,
			MIGRATION_27_28,
		).use { database ->
			database.query(
				"SELECT initial_activation_ordinal, last_completed_ordinal, " +
					"required_through_ordinal FROM legacy_v27_projection_target " +
					"WHERE projection_id = 'event-tracking-frame' AND projection_version = 1",
			).use { cursor ->
				assertTrue(cursor.moveToFirst())
				assertEquals(2L, cursor.getLong(0))
				assertEquals(1L, cursor.getLong(1))
				assertEquals(1L, cursor.getLong(2))
			}
		}
	}

	private fun assertMigrationState(database: SupportSQLiteDatabase) {
		database.query(
			"SELECT revision, collected_data_epoch, retained_from_ms, " +
				"deleted_source_event_high_water_ordinal " +
				"FROM source_evidence_state WHERE id = 1",
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals(41L, cursor.getLong(0))
			assertEquals(7L, cursor.getLong(1))
			assertEquals(123_456L, cursor.getLong(2))
			assertEquals(0L, cursor.getLong(3))
		}
		database.query(
			"SELECT state, lifecycle_revision, completed_at_ms, failure_code, session_mode, " +
				"current_manifest_revision, current_intent_revision, current_service_run_id, " +
				"lifecycle_lease_generation, " +
				"lifecycle_boot_id, automation_epoch FROM logical_tracking_session " +
				"WHERE logical_tracking_id = '${PopulatedV27Fixture.LOGICAL_TRACKING_ID}'",
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals("FINALIZED", cursor.getString(0))
			assertEquals(4L, cursor.getLong(1))
			assertTrue(cursor.isNull(2))
			assertEquals(V28_MIGRATION_INTERRUPTION_REASON, cursor.getString(3))
			assertEquals("LEGACY_UNKNOWN", cursor.getString(4))
			assertTrue(cursor.isNull(5))
			assertTrue(cursor.isNull(6))
			assertTrue(cursor.isNull(7))
			assertEquals(0L, cursor.getLong(8))
			assertTrue(cursor.isNull(9))
			assertTrue(cursor.isNull(10))
		}
		database.query(
			"SELECT state, completed_at_ms, completion_reason, boot_id, lease_generation, " +
				"start_origin, desired_foreground_capability_flags, " +
				"applied_foreground_capability_flags, runtime_acknowledgement, " +
				"runtime_failure_code, run_revision, session_segment_id, " +
				"presentation_acknowledgement, presentation_acknowledged_at_ms " +
				"FROM source_service_run " +
				"WHERE service_run_id = '${PopulatedV27Fixture.SERVICE_RUN_ID}'",
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals("FINALIZED", cursor.getString(0))
			assertTrue(cursor.isNull(1))
			assertEquals(V28_MIGRATION_INTERRUPTION_REASON, cursor.getString(2))
			assertEquals("LEGACY_UNKNOWN", cursor.getString(3))
			assertEquals(0L, cursor.getLong(4))
			assertEquals("AUTOMATIC_BACKGROUND_START", cursor.getString(5))
			assertEquals(5L, cursor.getLong(6))
			assertEquals(5L, cursor.getLong(7))
			assertEquals("TERMINAL_FAILURE", cursor.getString(8))
			assertEquals(V28_MIGRATION_INTERRUPTION_REASON, cursor.getString(9))
			assertEquals(1L, cursor.getLong(10))
			assertTrue(cursor.isNull(11))
			assertEquals(SourceServiceRunEntity.PRESENTATION_LEGACY_UNVERIFIABLE, cursor.getString(12))
			assertTrue(cursor.isNull(13))
		}
		database.query("PRAGMA index_list(source_service_run)").use { cursor ->
			val nameColumn = cursor.getColumnIndexOrThrow("name")
			val uniqueColumn = cursor.getColumnIndexOrThrow("unique")
			var foundExactBindingIndex = false
			while (cursor.moveToNext()) {
				if (cursor.getString(nameColumn) == "idx_source_service_run_session_segment") {
					assertEquals(1, cursor.getInt(uniqueColumn))
					foundExactBindingIndex = true
				}
			}
			assertTrue(foundExactBindingIndex)
		}
		database.query("PRAGMA table_info(source_applied_plan_state)").use { cursor ->
			val nameColumn = cursor.getColumnIndexOrThrow("name")
			val columns = buildSet {
				while (cursor.moveToNext()) add(cursor.getString(nameColumn))
			}
			assertTrue("applied_payload_version" in columns)
			assertTrue("applied_payload" in columns)
			assertTrue("applied_payload_checksum" in columns)
		}
		database.query(
			"SELECT end_time_ms, legacy_runtime_fenced FROM tracker_run WHERE id = 1",
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertTrue(cursor.isNull(0))
			assertEquals(1L, cursor.getLong(1))
		}
		assertTableCount(database, "source_coordinator_lease", 0)
		assertTableCount(database, "source_policy", 0)
		assertTableCount(database, "source_consent_epoch", 0)
		listOf(
			"session_manifest_version",
			"session_manifest_source",
			"session_lifecycle_intent_version",
			"source_caller_accepted_authority",
			"lifecycle_desired_action",
			"activity_automatic_start_action",
			"source_demand",
			"provider_registration_generation",
			"source_authorization",
		).forEach { table -> assertTableCount(database, table, 0) }
		database.query("PRAGMA table_info(session_lifecycle_intent_version)").use { cursor ->
			val nameColumn = cursor.getColumnIndexOrThrow("name")
			val notNullColumn = cursor.getColumnIndexOrThrow("notnull")
			val columns = buildMap {
				while (cursor.moveToNext()) put(cursor.getString(nameColumn), cursor.getInt(notNullColumn))
			}
			assertEquals(0, columns["source_caller_authority_reference"])
		}
		database.query("PRAGMA table_info(source_caller_accepted_authority)").use { cursor ->
			val nameColumn = cursor.getColumnIndexOrThrow("name")
			val columns = buildSet {
				while (cursor.moveToNext()) add(cursor.getString(nameColumn))
			}
			assertTrue("reference" in columns)
			assertTrue("format_version" in columns)
			assertTrue("retained_from_ms" in columns)
			assertTrue("effect_checksum" in columns)
			assertTrue("retired_at_ms" in columns)
			assertTrue("retire_reason" in columns)
		}
		database.query("PRAGMA table_info(source_demand)").use { cursor ->
			val nameColumn = cursor.getColumnIndexOrThrow("name")
			val notNullColumn = cursor.getColumnIndexOrThrow("notnull")
			val columns = buildMap {
				while (cursor.moveToNext()) put(cursor.getString(nameColumn), cursor.getInt(notNullColumn))
			}
			assertEquals(1, columns["minimum_acquisition_spec"])
			assertEquals(1, columns["adaptive_reduction_allowed"])
			assertEquals(0, columns["requested_delivery_latency_ms"])
			assertEquals(0, columns["source_caller_authority_reference"])
			assertEquals(0, columns["live_ambient_retention_policy_id"])
			assertEquals(0, columns["live_ambient_retention_approval_revision"])
		}
		database.query("PRAGMA table_info(source_authorization)").use { cursor ->
			val nameColumn = cursor.getColumnIndexOrThrow("name")
			val notNullColumn = cursor.getColumnIndexOrThrow("notnull")
			val columns = buildMap {
				while (cursor.moveToNext()) put(cursor.getString(nameColumn), cursor.getInt(notNullColumn))
			}
			assertEquals(0, columns["live_ambient_retention_policy_id"])
			assertEquals(0, columns["live_ambient_retention_approval_revision"])
		}
		database.query("PRAGMA table_info(provider_registration_generation)").use { cursor ->
			val nameColumn = cursor.getColumnIndexOrThrow("name")
			val typeColumn = cursor.getColumnIndexOrThrow("type")
			val notNullColumn = cursor.getColumnIndexOrThrow("notnull")
			val defaultValueColumn = cursor.getColumnIndexOrThrow("dflt_value")
			var residencyType: String? = null
			var residencyNotNull: Int? = null
			var residencyDefault: String? = null
			var processType: String? = null
			var processNotNull: Int? = null
			var processDefault: String? = null
			var captureBarrierType: String? = null
			var captureBarrierNotNull: Int? = null
			var captureBarrierDefault: String? = null
			while (cursor.moveToNext()) {
				when (cursor.getString(nameColumn)) {
					"provider_residency" -> {
						residencyType = cursor.getString(typeColumn)
						residencyNotNull = cursor.getInt(notNullColumn)
						residencyDefault = if (cursor.isNull(defaultValueColumn)) {
							null
						} else cursor.getString(defaultValueColumn)
					}

					"provider_process_incarnation_id" -> {
						processType = cursor.getString(typeColumn)
						processNotNull = cursor.getInt(notNullColumn)
						processDefault = if (cursor.isNull(defaultValueColumn)) {
							null
						} else cursor.getString(defaultValueColumn)
					}

					"capture_callback_barrier_authorization_revision" -> {
						captureBarrierType = cursor.getString(typeColumn)
						captureBarrierNotNull = cursor.getInt(notNullColumn)
						captureBarrierDefault = if (cursor.isNull(defaultValueColumn)) {
							null
						} else cursor.getString(defaultValueColumn)
					}
				}
			}
			assertEquals("TEXT", residencyType)
			assertEquals(1, residencyNotNull)
			assertNull(residencyDefault)
			assertEquals("TEXT", processType)
			assertEquals(0, processNotNull)
			assertNull(processDefault)
			assertEquals("INTEGER", captureBarrierType)
			assertEquals(1, captureBarrierNotNull)
			assertEquals("0", captureBarrierDefault)
		}
		assertTableCount(database, "location_sample", 1)
		assertTableCount(database, "location_observation", 1)
		assertTableCount(database, "location_projection_observation", 1)
		assertTableCount(database, "location_projection_point", 1)
		assertTableCount(database, "step_interval", 2)
		// v27 observations remain byte-for-byte facts; migration must not invent semantics.
		assertTableCount(database, "step_fact_revision", 0)
		assertTableCount(database, "collected_data_deletion_operation", 0)
		assertTableCount(database, "retention_work_execution_receipt", 0)
		assertTableCount(database, "source_event_retention_proof", 0)
		assertTableCount(database, "source_event_retention_scope_proof", 0)
		assertTableCount(database, "captured_radio_fact_retention_proof", 0)
		database.query("PRAGMA table_info(collected_data_deletion_operation)").use { cursor ->
			val columns = buildSet {
				val nameColumn = cursor.getColumnIndexOrThrow("name")
				while (cursor.moveToNext()) add(cursor.getString(nameColumn))
			}
			assertTrue("retention_work_execution_id" in columns)
			assertTrue("retention_destructive_plan" in columns)
			assertTrue("settled_retained_from_ms" in columns)
			assertTrue("source_maintenance_at_ms" in columns)
			assertTrue("retention_active_sources" in columns)
		}
		database.query("PRAGMA table_info(retention_work_execution_receipt)").use { cursor ->
			val columns = buildSet {
				val nameColumn = cursor.getColumnIndexOrThrow("name")
				while (cursor.moveToNext()) add(cursor.getString(nameColumn))
			}
			assertTrue("execution_id" in columns)
			assertTrue("work_request_id" in columns)
			assertTrue("execution_generation" in columns)
			assertTrue("worker_kind" in columns)
			assertTrue("started_at_ms" in columns)
			assertTrue("state" in columns)
			assertTrue("destructive_plan" in columns)
			assertTrue("updated_at_ms" in columns)
		}
		database.query("PRAGMA table_info(source_event_retention_proof)").use { cursor ->
			val columns = buildSet {
				val nameColumn = cursor.getColumnIndexOrThrow("name")
				while (cursor.moveToNext()) add(cursor.getString(nameColumn))
			}
			assertEquals(
				setOf(
					"source_kind",
					"event_id",
					"source_admission_ordinal",
					"purpose_eligibility_mask",
					"source_policy_revision",
					"capture_consent_epoch",
					"collected_data_epoch",
					"logical_tracking_id",
					"service_run_id",
					"scope_deletion_generation",
					"logical_run_scope_digest",
					"wal_payload_checksum",
					"wal_integrity_identity",
					"proof_authority_fingerprint",
					"reason",
					"effect_checksum",
				),
				columns,
			)
		}
		database.query("PRAGMA table_info(source_event_retention_scope_proof)").use { cursor ->
			val columns = buildSet {
				val nameColumn = cursor.getColumnIndexOrThrow("name")
				while (cursor.moveToNext()) add(cursor.getString(nameColumn))
			}
			assertEquals(
				setOf(
					"source_kind",
					"purpose",
					"logical_tracking_id",
					"service_run_id",
					"source_policy_revision",
					"capture_consent_epoch",
					"collected_data_epoch",
					"scope_deletion_generation",
					"logical_run_scope_digest",
					"retained_event_high_water_ordinal",
					"retained_event_authority_checksum",
					"effect_checksum",
				),
				columns,
			)
		}
		database.query("PRAGMA table_info(captured_radio_fact_retention_proof)").use { cursor ->
			val columns = buildSet {
				val nameColumn = cursor.getColumnIndexOrThrow("name")
				while (cursor.moveToNext()) add(cursor.getString(nameColumn))
			}
			assertTrue("source_kind" in columns)
			assertTrue("logical_fact_id" in columns)
			assertTrue("source_event_id" in columns)
			assertTrue("logical_tracking_id" in columns)
			assertTrue("service_run_id" in columns)
			assertTrue("scope_deletion_generation" in columns)
			assertTrue("aggregate_owner_logical_fact_id" in columns)
			assertTrue("aggregate_owner_cursor_revision" in columns)
			assertTrue("retained_from_ms" in columns)
			assertTrue("effect_checksum" in columns)
		}
		assertIndexColumns(
			database,
			"idx_source_event_retention_scope_run",
			listOf("source_kind", "logical_tracking_id", "service_run_id"),
		)
		assertIndexColumns(
			database,
			"idx_captured_radio_retention_event",
			listOf("source_kind", "source_event_id"),
		)
		assertIndexColumns(
			database,
			"idx_captured_radio_retention_floor",
			listOf("source_kind", "retained_from_ms"),
		)
		assertTableCount(database, "ambient_steps_fact_revision", 0)
		assertEquals(
			StepsCountDomainSchemaState.ValidV2,
			StepsCountDomainSchema.inspect(database),
		)
		assertTableCount(database, StepsCountDomainSchema.RECEIPT_TABLE, 0)
		assertTableCount(database, StepsCountDomainSchema.OWNER_TABLE, 0)
		assertTableCount(database, StepsCountDomainSchema.COMPLETENESS_MARKER_TABLE, 0)
		assertTableCount(database, StepsCountDomainSchema.SCHEMA_MARKER_TABLE, 1)
		assertIndexColumns(
			database,
			"idx_steps_count_domain_receipt_owner",
			listOf("owner_kind", "owner_identity", "owner_revision"),
		)
		assertIndexColumns(
			database,
			"idx_steps_count_domain_owner_terminal_age",
			listOf("operation", "linked_at_ms", "owner_kind", "owner_identity"),
		)
		listOf(
			StepsCountDomainSchema.TERMINAL_OWNER_TRIGGER,
			StepsCountDomainSchema.AMBIENT_NO_RESURRECTION_TRIGGER,
			StepsCountDomainSchema.AMBIENT_RETRACTION_TRIGGER,
		).forEach { trigger ->
			database.query(
				"SELECT 1 FROM sqlite_master WHERE type = 'trigger' AND name = ?",
				arrayOf(trigger),
			).use { cursor -> assertTrue(trigger, cursor.moveToFirst()) }
		}
		assertTableCount(database, "ambient_steps_retention_authority", 0)
		assertTableCount(database, "ambient_steps_native_replay_footprint", 0)
		listOf(
			"ambient_steps_retention_authority",
			"ambient_wifi_retention_authority",
			"ambient_cell_retention_authority",
		).forEach { table ->
			database.query("PRAGMA table_info($table)").use { cursor ->
				val nameColumn = cursor.getColumnIndexOrThrow("name")
				val columns = buildSet {
					while (cursor.moveToNext()) add(cursor.getString(nameColumn))
				}
				assertTrue("collected_data_epoch" in columns)
				assertTrue("retained_from_ms" in columns)
			}
		}
		listOf(
			"ambient_steps_fact_revision",
			"ambient_steps_import_cursor",
		).forEach { table ->
			database.query("PRAGMA table_info($table)").use { cursor ->
				val nameColumn = cursor.getColumnIndexOrThrow("name")
				val columns = buildSet {
					while (cursor.moveToNext()) add(cursor.getString(nameColumn))
				}
				assertTrue("retention_scope" in columns)
				assertTrue("retention_policy_id" in columns)
				assertTrue("retention_approval_revision" in columns)
			}
		}
		assertIndexColumns(
			database,
			"idx_ambient_steps_fact_registration_window",
			listOf(
				"provider",
				"registration_generation",
				"continuity_segment_generation",
				"window_start_time_ms",
			),
		)
		assertIndexColumns(
			database,
			"idx_ambient_steps_retention_scope",
			listOf("scope"),
		)
		assertIndexColumns(
			database,
			"idx_ambient_steps_native_footprint_owner",
			listOf("owner_day_identity"),
		)
		assertTableCount(database, "ambient_steps_import_cursor", 0)
		assertTableCount(database, "ambient_steps_import_gap", 0)
		assertTableCount(database, "ambient_steps_import_authority_transition", 0)
		assertIndexColumns(
			database,
			"idx_ambient_steps_import_cursor_progress",
			listOf("provider", "status", "imported_through_time_ms"),
		)
		assertIndexColumns(
			database,
			"idx_ambient_steps_import_gap_window",
			listOf("gap_start_time_ms", "gap_end_time_ms"),
		)
		assertTableCount(database, "steps_goal_effect", 0)
		assertTableCount(database, "steps_goal_repair_day", 0)
		database.query("PRAGMA table_info(steps_goal_effect)").use { cursor ->
			val columns = buildSet {
				val nameColumn = cursor.getColumnIndexOrThrow("name")
				while (cursor.moveToNext()) add(cursor.getString(nameColumn))
			}
			assertTrue("completion_points_micros" in columns)
			assertTrue("completion_xp" in columns)
		}
		database.query("PRAGMA table_info(achievement_progress)").use { cursor ->
			val columns = buildSet {
				val nameColumn = cursor.getColumnIndexOrThrow("name")
				while (cursor.moveToNext()) add(cursor.getString(nameColumn))
			}
			assertTrue("authority_kind" in columns)
			assertTrue("authority_revision" in columns)
			assertTrue("authority_digest" in columns)
			assertTrue("authority_state" in columns)
			assertTrue("last_unlocked_at" in columns)
			assertTrue("qualified_notification_claimed_tier_index" in columns)
		}
		database.query("PRAGMA table_info(xp_ledger)").use { cursor ->
			val columns = buildSet {
				val nameColumn = cursor.getColumnIndexOrThrow("name")
				while (cursor.moveToNext()) add(cursor.getString(nameColumn))
			}
			assertTrue("source_key" in columns)
			assertTrue("source_revision" in columns)
		}
		assertIndexColumns(
			database,
			"index_xp_ledger_source_source_key",
			listOf("source", "source_key"),
		)
		assertTableCount(database, "imported_steps_entry", 0)
		assertTableCount(database, "imported_steps_run", 0)
		assertTableCount(database, "imported_steps_manifest", 0)
		assertIndexColumns(
			database,
			"idx_imported_steps_entry_cursor",
			listOf("start_time_ms", "identity"),
		)
		assertIndexColumns(database, "idx_imported_steps_run_segment", listOf("session_segment_id"))
		database.query("PRAGMA table_info(imported_steps_run)").use { cursor ->
			val nullable = buildMap {
				while (cursor.moveToNext()) put(cursor.getString(1), cursor.getInt(3))
			}
			assertEquals(0, nullable["session_segment_id"])
			assertEquals(0, nullable["retained_checksum"])
		}
		assertTableCount(database, "imported_pressure_entry_revision", 0)
		assertTableCount(database, "imported_pressure_run", 0)
		assertTableCount(database, "imported_pressure_window", 0)
		assertTableCount(database, "imported_pressure_entry_deletion", 0)
		assertTableCount(database, "imported_pressure_deletion_generation", 0)
		assertIndexColumns(
			database,
			"idx_imported_pressure_window_run",
			listOf("entry_identity", "entry_import_revision", "run_identity"),
		)
		// Legacy pressure_sample rows lack v4 qualification and must never be backfilled.
		assertTableCount(database, "pressure_fact_revision", 0)
		assertTableCount(database, "pressure_fact_retention_authority", 0)
		assertTableCount(database, "pressure_fact_retention_revision_authority", 0)
		database.query("PRAGMA table_info(pressure_fact_retention_authority)").use { cursor ->
			val nameColumn = cursor.getColumnIndexOrThrow("name")
			val columns = buildSet {
				while (cursor.moveToNext()) add(cursor.getString(nameColumn))
			}
			assertTrue("logical_fact_id" in columns)
			assertTrue("current_source_event_id" in columns)
			assertTrue("trigger_source_event_id" in columns)
			assertTrue("retained_from_ms" in columns)
			assertTrue("lineage_effect_checksum" in columns)
			assertTrue("revision_authority_set_checksum" in columns)
			assertTrue("effect_checksum" in columns)
		}
		database.query(
			"PRAGMA table_info(pressure_fact_retention_revision_authority)",
		).use { cursor ->
			val nameColumn = cursor.getColumnIndexOrThrow("name")
			val columns = buildSet {
				while (cursor.moveToNext()) add(cursor.getString(nameColumn))
			}
			assertTrue("logical_fact_id" in columns)
			assertTrue("semantic_revision" in columns)
			assertTrue("source_event_id" in columns)
			assertTrue("source_admission_ordinal" in columns)
			assertTrue("revision_effect_checksum" in columns)
			assertTrue("parent_authority_checksum" in columns)
			assertTrue("effect_checksum" in columns)
		}
		// Legacy Activity snapshots lack captured-window authority and must never be backfilled.
		assertTableCount(database, "activity_captured_registration_plan", 0)
		assertTableCount(database, "activity_captured_window_revision", 0)
		assertTableCount(database, "activity_captured_fragment", 0)
		assertTableCount(database, "activity_captured_evidence", 0)
		assertTableCount(database, "activity_captured_window_cursor", 0)
		// v27 Cell samples likewise cannot acquire v28 WAL/authority provenance by migration.
		assertTableCount(database, "cell_captured_fact_revision", 0)
		assertTableCount(database, "cell_captured_fact_cursor", 0)
		assertTableCount(database, "cell_capture_deletion_generation", 0)
		// Legacy Wi-Fi observations have no v28 WAL/provider authority and remain unpromoted.
		assertTableCount(database, "wifi_captured_fact_revision", 0)
		assertTableCount(database, "wifi_captured_fact_cursor", 0)
		assertTableCount(database, "wifi_capture_deletion_generation", 0)
		assertIndexColumns(
			database = database,
			indexName = "idx_pressure_fact_revision_service_run_scope",
			expected = listOf(
				"service_run_id",
				"logical_tracking_id",
				"writer_projection_id",
				"writer_projection_version",
				"logical_fact_id",
				"semantic_revision",
			),
		)
		assertIndexColumns(
			database = database,
			indexName = "idx_activity_captured_evidence_writer_admission",
			expected = listOf(
				"writer_projection_id",
				"writer_projection_version",
				"source_admission_ordinal",
			),
		)
		assertIndexColumns(
			database = database,
			indexName = "idx_pressure_fact_revision_writer_admission",
			expected = listOf(
				"writer_projection_id",
				"writer_projection_version",
				"source_admission_ordinal",
			),
		)
		assertIndexColumns(
			database = database,
			indexName = "idx_pressure_retention_current_event",
			expected = listOf(
				"writer_projection_id",
				"writer_projection_version",
				"current_source_event_id",
			),
		)
		assertIndexColumns(
			database = database,
			indexName = "idx_pressure_retention_trigger_evidence",
			expected = listOf(
				"trigger_source_event_id",
				"trigger_source_admission_ordinal",
			),
		)
		assertIndexColumns(
			database = database,
			indexName = "idx_pressure_retention_revision_event",
			expected = listOf(
				"writer_projection_id",
				"writer_projection_version",
				"source_event_id",
			),
		)
		assertIndexColumns(
			database = database,
			indexName = "idx_pressure_retention_revision_admission",
			expected = listOf(
				"writer_projection_id",
				"writer_projection_version",
				"source_admission_ordinal",
			),
		)
		database.query(
			"SELECT 1 FROM sqlite_master WHERE type = 'trigger' AND name = ?",
			arrayOf("reject_pressure_fact_retention_resurrection"),
		).use { cursor ->
			assertTrue("Pressure retention resurrection trigger", cursor.moveToFirst())
		}
		assertIndexColumns(
			database = database,
			indexName = "idx_wifi_captured_fact_admission",
			expected = listOf(
				"writer_projection_id",
				"writer_projection_version",
				"source_admission_ordinal",
			),
		)
		assertIndexColumns(
			database = database,
			indexName = "idx_cell_captured_fact_admission",
			expected = listOf(
				"writer_projection_id",
				"writer_projection_version",
				"source_admission_ordinal",
			),
		)
		database.query("PRAGMA table_info(location_observation_decision)").use { cursor ->
			val columns = buildSet {
				while (cursor.moveToNext()) add(cursor.getString(1))
			}
			assertTrue("writer_projection_id" in columns)
			assertTrue("writer_projection_version" in columns)
			assertTrue("writer_binding_generation" in columns)
			assertTrue("writer_owner_generation" in columns)
		}
		assertTableCount(database, "source_deletion_fence", 0)
		assertTableCount(database, "source_destination_owner", 5)
		database.query(
			"SELECT owner, owner_generation FROM source_destination_owner " +
				"WHERE source_kind = 1 AND destination = 'SESSION_LOCATION'",
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals("EXISTING_LOCATION_CANONICAL_PIPELINE", cursor.getString(0))
			assertEquals(1L, cursor.getLong(1))
		}
		database.query(
			"SELECT owner, owner_generation FROM source_destination_owner " +
				"WHERE source_kind = 2 AND destination = 'SESSION_ACTIVITY'",
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals("LEGACY_ACTIVITY_SNAPSHOT", cursor.getString(0))
			assertEquals(1L, cursor.getLong(1))
		}
		database.query(
			"SELECT owner, owner_generation FROM source_destination_owner " +
				"WHERE source_kind = 3 AND destination = 'SESSION_STEPS'",
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals("LEGACY_STEP_INTERVAL", cursor.getString(0))
			assertEquals(1L, cursor.getLong(1))
		}
		database.query(
			"SELECT owner, owner_generation FROM source_destination_owner " +
				"WHERE source_kind = 3 AND destination = 'AMBIENT_STEPS'",
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals("AMBIENT_STEPS_FACTS", cursor.getString(0))
			assertEquals(1L, cursor.getLong(1))
		}
		database.query(
			"SELECT owner, owner_generation FROM source_destination_owner " +
				"WHERE source_kind = 4 AND destination = 'SESSION_PRESSURE'",
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals("LEGACY_PRESSURE_SAMPLE", cursor.getString(0))
			assertEquals(1L, cursor.getLong(1))
		}
		database.query("PRAGMA table_info(step_fact_revision)").use { cursor ->
			val columns = buildMap {
				while (cursor.moveToNext()) {
					put(
						cursor.getString(cursor.getColumnIndexOrThrow("name")),
						cursor.getInt(cursor.getColumnIndexOrThrow("notnull")) to
							cursor.getInt(cursor.getColumnIndexOrThrow("pk")),
					)
				}
			}
			assertEquals(0 to 0, columns["step_interval_id"])
			assertEquals(0 to 0, columns["interval_start_time_ms"])
			assertEquals(0 to 0, columns["effective_step_count"])
			assertEquals(1 to 0, columns["scope_deletion_generation"])
			assertEquals(1 to 1, columns["writer_projection_id"])
			assertEquals(1 to 2, columns["writer_projection_version"])
			assertEquals(1 to 3, columns["logical_fact_id"])
			assertEquals(1 to 4, columns["semantic_revision"])
		}
		database.query("PRAGMA foreign_key_list(step_fact_revision)").use { cursor ->
			assertFalse(cursor.moveToFirst())
		}
		assertTableCount(database, "activity_snapshot", 1)
		assertTableCount(database, "wifi_observation", 1)
		assertTableCount(database, "cell_sample", 1)
		assertTableCount(database, "pressure_sample", 1)
		assertTableCount(database, "session_segment", 1)
		database.query("PRAGMA index_list(session_segment)").use { cursor ->
			val indices = buildMap {
				while (cursor.moveToNext()) put(cursor.getString(1), cursor.getInt(2))
			}
			assertEquals(0, indices["idx_session_segment_logical_tracking"])
			assertEquals(1, indices["idx_session_segment_service_run"])
		}
		assertTableCount(database, "daily_summary", 1)
		database.query(
			"SELECT total_distance_m, total_steps, active_tracking_ms, calendar_zone_id " +
				"FROM daily_summary",
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals(125.5f, cursor.getFloat(0), 0f)
			assertEquals(23, cursor.getInt(1))
			assertEquals(60_000L, cursor.getLong(2))
			// v27 materialization never persisted its ZoneId; migration must not invent one.
			assertTrue(cursor.isNull(3))
		}
		assertTableCount(database, "source_registration_state", 1)
		assertTableCount(database, "source_runtime_state", 1)
		assertTableCount(database, "source_event_wal", 1)
		database.query("PRAGMA table_info(source_event_wal)").use { cursor ->
			var receivedWallTimeColumn: Pair<Int, String?>? = null
			while (cursor.moveToNext()) {
				if (cursor.getString(cursor.getColumnIndexOrThrow("name")) == "received_wall_time_ms") {
					receivedWallTimeColumn =
						cursor.getInt(cursor.getColumnIndexOrThrow("notnull")) to
							cursor.getString(cursor.getColumnIndexOrThrow("dflt_value"))
				}
			}
			assertEquals(0 to null, receivedWallTimeColumn)
		}
		database.query("PRAGMA index_list(source_event_wal)").use { cursor ->
			var sourceRetentionUnique: Int? = null
			while (cursor.moveToNext()) {
				if (cursor.getString(1) == "idx_source_event_wal_source_retention") {
					sourceRetentionUnique = cursor.getInt(2)
				}
			}
			assertEquals(0, sourceRetentionUnique)
		}
		assertTableCount(database, "source_product_projection_lane", 0)
		database.query("PRAGMA table_info(source_product_projection_lane)").use { cursor ->
			val columns = buildMap {
				while (cursor.moveToNext()) put(cursor.getString(1), cursor.getInt(5))
			}
			assertEquals(1, columns["source_kind"])
			assertEquals(2, columns["binding_generation"])
			assertTrue("capture_mode_mask" in columns)
			assertTrue("capture_admission_cutoff_ordinal" in columns)
			assertTrue("terminal_disposition" in columns)
			assertTrue("terminal_at_ms" in columns)
		}
		database.query("PRAGMA index_list(source_product_projection_lane)").use { cursor ->
			var writerIdentityUnique: Int? = null
			while (cursor.moveToNext()) {
				if (cursor.getString(1) == "idx_source_product_projection_lane_identity") {
					writerIdentityUnique = cursor.getInt(2)
				}
			}
			assertEquals(0, writerIdentityUnique)
		}
		assertTableCount(database, "source_projection_registration", 1)
		assertTableCount(database, "source_projection_checkpoint", 1)
		assertTableCount(database, "source_projection_outbox", 1)
		assertTableCount(database, "legacy_v27_projection_drain", 1)
		assertTableCount(database, "legacy_v27_projection_target", 4)
		assertTableCount(database, "source_session_completeness", 1)
		database.query(
			"SELECT service_run_id, source_kind, source_instance_id, registration_generation, " +
				"last_admission_ordinal, last_source_sequence, app_drain_complete, provider_coverage, " +
				"stop_status, unresolved_sequence_start, unresolved_sequence_end, updated_at_ms " +
				"FROM source_session_completeness WHERE logical_tracking_id = " +
				"'${PopulatedV27Fixture.LOGICAL_TRACKING_ID}'",
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals(LEGACY_V27_UNATTRIBUTED_SERVICE_RUN_ID, cursor.getString(0))
			assertEquals(1L, cursor.getLong(1))
			assertEquals(PopulatedV27Fixture.COMPLETENESS_SOURCE_INSTANCE_ID, cursor.getString(2))
			assertEquals(PopulatedV27Fixture.COMPLETENESS_REGISTRATION_GENERATION, cursor.getLong(3))
			assertEquals(PopulatedV27Fixture.COMPLETENESS_LAST_ADMISSION_ORDINAL, cursor.getLong(4))
			assertEquals(PopulatedV27Fixture.COMPLETENESS_LAST_SOURCE_SEQUENCE, cursor.getLong(5))
			assertEquals(0L, cursor.getLong(6))
			assertEquals("UNKNOWN", cursor.getString(7))
			assertEquals("INCOMPLETE", cursor.getString(8))
			assertEquals(PopulatedV27Fixture.COMPLETENESS_UNRESOLVED_SEQUENCE, cursor.getLong(9))
			assertEquals(PopulatedV27Fixture.COMPLETENESS_UNRESOLVED_SEQUENCE, cursor.getLong(10))
			assertEquals(PopulatedV27Fixture.END_MS, cursor.getLong(11))
			assertFalse(cursor.moveToNext())
		}
		database.query("PRAGMA table_info(source_session_completeness)").use { cursor ->
			val primaryKeyPositions = buildMap {
				while (cursor.moveToNext()) put(cursor.getString(1), cursor.getInt(5))
			}
			assertEquals(1, primaryKeyPositions["logical_tracking_id"])
			assertEquals(2, primaryKeyPositions["service_run_id"])
			assertEquals(3, primaryKeyPositions["source_kind"])
			assertEquals(4, primaryKeyPositions["source_instance_id"])
			assertEquals(5, primaryKeyPositions["registration_generation"])
		}
		assertTableCount(database, "pending_signal", 1)
		database.query(
			"SELECT steps_writer_owner, steps_writer_owner_generation, " +
				"pressure_writer_owner, pressure_writer_owner_generation FROM pending_signal " +
				"WHERE signal_id = 'v27-pending-signal'",
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals(SourceDestinationOwnerEntity.OWNER_LEGACY_STEP_INTERVAL, cursor.getString(0))
			assertEquals(SourceDestinationOwnerEntity.INITIAL_LEGACY_GENERATION, cursor.getLong(1))
			assertTrue(cursor.isNull(2))
			assertTrue(cursor.isNull(3))
			assertFalse(cursor.moveToNext())
		}
		database.query("PRAGMA table_info(pending_signal)").use { cursor ->
			val columns = buildMap {
				while (cursor.moveToNext()) {
					put(
						cursor.getString(cursor.getColumnIndexOrThrow("name")),
						cursor.getInt(cursor.getColumnIndexOrThrow("notnull")) to
							cursor.getString(cursor.getColumnIndexOrThrow("dflt_value")),
					)
				}
			}
			assertEquals(0 to null, columns["steps_writer_owner"])
			assertEquals(0 to null, columns["steps_writer_owner_generation"])
			assertEquals(0 to null, columns["pressure_writer_owner"])
			assertEquals(0 to null, columns["pressure_writer_owner_generation"])
		}
		fun assertWriterOwnerRejected(update: String) {
			val failure = runCatching { database.execSQL(update) }.exceptionOrNull()
			assertTrue(
				generateSequence(failure) { it.cause }
					.any { it is SQLiteConstraintException },
			)
		}
		assertWriterOwnerRejected(
			"UPDATE pending_signal SET steps_writer_owner = 'UNKNOWN_STEPS_OWNER', " +
				"steps_writer_owner_generation = 1 WHERE signal_id = 'v27-pending-signal'",
		)
		assertWriterOwnerRejected(
			"UPDATE pending_signal SET steps_writer_owner = NULL " +
				"WHERE signal_id = 'v27-pending-signal'",
		)
		assertWriterOwnerRejected(
			"UPDATE pending_signal SET steps_writer_owner_generation = 0 " +
				"WHERE signal_id = 'v27-pending-signal'",
		)
		database.execSQL(
			"UPDATE pending_signal SET steps_writer_owner = 'STEPS_SESSION_FACTS', " +
				"steps_writer_owner_generation = 2 WHERE signal_id = 'v27-pending-signal'",
		)
		database.execSQL(
			"UPDATE pending_signal SET steps_writer_owner = 'LEGACY_STEP_INTERVAL', " +
				"steps_writer_owner_generation = 1 WHERE signal_id = 'v27-pending-signal'",
		)
		assertWriterOwnerRejected(
			"UPDATE pending_signal SET pressure_writer_owner = 'UNKNOWN_PRESSURE_OWNER', " +
				"pressure_writer_owner_generation = 2 WHERE signal_id = 'v27-pending-signal'",
		)
		assertWriterOwnerRejected(
			"UPDATE pending_signal SET pressure_writer_owner = NULL, " +
				"pressure_writer_owner_generation = 2 WHERE signal_id = 'v27-pending-signal'",
		)
		assertWriterOwnerRejected(
			"UPDATE pending_signal SET pressure_writer_owner = 'LEGACY_PRESSURE_SAMPLE', " +
				"pressure_writer_owner_generation = 0 WHERE signal_id = 'v27-pending-signal'",
		)
		database.execSQL(
			"UPDATE pending_signal SET pressure_writer_owner = 'PRESSURE_SESSION_FACTS', " +
				"pressure_writer_owner_generation = 3 WHERE signal_id = 'v27-pending-signal'",
		)
		database.execSQL(
			"UPDATE pending_signal SET pressure_writer_owner = NULL, " +
				"pressure_writer_owner_generation = NULL WHERE signal_id = 'v27-pending-signal'",
		)
		assertTableCount(database, "quarantined_signal", 1)
		database.query(
			"SELECT created_at, acquired_at_ms FROM quarantined_signal " +
				"WHERE signal_id = 'v27-quarantine'",
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals(1_234L, cursor.getLong(0))
			assertEquals(0L, cursor.getLong(1))
			assertFalse(cursor.moveToNext())
		}
		assertTableCount(database, "import_job_receipt", 1)
		assertTableCount(database, "import_entry_receipt", 1)
		database.query(
			"SELECT payload FROM source_runtime_state WHERE source_kind = 1 AND owner_scope = 'SESSION'",
		).use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertArrayEquals(byteArrayOf(1, 2, 3), cursor.getBlob(0))
		}
	}

	private suspend fun assertProductionQueriesPreserveV27Facts(database: AppDatabase) {
		val pending = database.pendingSignalDao().getBySignalIds(listOf("v27-pending-signal")).single()
		assertEquals(SourceDestinationOwnerEntity.OWNER_LEGACY_STEP_INTERVAL, pending.stepsWriterOwner)
		assertEquals(
			SourceDestinationOwnerEntity.INITIAL_LEGACY_GENERATION,
			pending.stepsWriterOwnerGeneration,
		)
		assertNull(pending.pressureWriterOwner)
		assertNull(pending.pressureWriterOwnerGeneration)
		val location = database.locationSampleDao().getChunkBetweenOrdered(
			fromMs = PopulatedV27Fixture.START_MS,
			toMs = PopulatedV27Fixture.END_MS,
			afterTimeMs = null,
			afterId = null,
			limit = 10,
		).single()
		assertEquals(101L, location.id)
		assertEquals(PopulatedV27Fixture.LAT_E7, location.latE7)
		assertEquals(PopulatedV27Fixture.LON_E7, location.lonE7)
		assertEquals(PopulatedV27Fixture.LOCATION_EVENT_ID, location.sourceEventId)
		assertEquals("gps", location.provider)
		assertEquals("boot-v27", location.clockDomainId)
		assertEquals("boot-v27", location.bootClockDomainId)
		assertEquals(9L, location.sourceRevision)

		val rawLocation = database.locationObservationDao()
			.getBetween(PopulatedV27Fixture.START_MS, PopulatedV27Fixture.END_MS)
			.single()
		assertEquals(111L, rawLocation.id)
		assertEquals(PopulatedV27Fixture.LOCATION_EVENT_ID, rawLocation.sourceEventId)
		assertEquals(6f, rawLocation.hAccM ?: error("missing horizontal accuracy"), 0f)
		assertEquals("boot-v27", rawLocation.clockDomainId)
		assertEquals(9L, rawLocation.sourceRevision)

		val projectionObservation = database.locationProjectionDao()
			.observations(PopulatedV27Fixture.LOGICAL_TRACKING_ID)
			.single()
		val projectionPoint = database.locationProjectionDao()
			.points(PopulatedV27Fixture.LOGICAL_TRACKING_ID)
			.single()
		assertEquals(PopulatedV27Fixture.LOCATION_EVENT_ID, projectionObservation.eventId)
		assertEquals(1L, projectionObservation.admissionOrdinal)
		assertEquals(125.5, projectionPoint.cumulativeDistanceMeters, 0.0)
		assertTrue(projectionPoint.accepted)

		val steps = database.stepIntervalDao()
			.getAllBetween(PopulatedV27Fixture.START_MS, PopulatedV27Fixture.END_MS)
		assertEquals(2, steps.size)
		assertEquals(
			23,
			database.stepIntervalDao().getTotalSteps(
				PopulatedV27Fixture.START_MS,
				PopulatedV27Fixture.END_MS,
			),
		)
		assertEquals(23, steps[0].stepCount)
		assertTrue(steps[1].sensorReset)
		assertEquals(12L, steps[0].observationStamp.sourceSequence)
		assertEquals("boot-v27", steps[0].observationStamp.clockDomainId)
		assertEquals("STEP_COUNTER_RESET", steps[1].observationStamp.capabilityFlags)

		val activity = database.activitySnapshotDao()
			.getAllBetween(PopulatedV27Fixture.START_MS, PopulatedV27Fixture.END_MS)
			.single()
		assertEquals(7, activity.activityType)
		assertEquals(87, activity.confidence)
		assertTrue(activity.isTransition)
		assertEquals(15L, activity.observationStamp.sourceSequence)
		assertEquals("ACTIVITY_RECOGNITION", activity.observationStamp.permissionPrecision)

		val wifi = database.wifiObservationDao().getChunkBetweenOrdered(
			PopulatedV27Fixture.START_MS,
			PopulatedV27Fixture.END_MS,
			null,
			null,
			10,
		).single()
		assertEquals("02:00:00:00:00:01", wifi.bssid)
		assertEquals("v27-fixture-network", wifi.ssid)
		assertEquals(5_180, wifi.frequency)
		assertEquals(PopulatedV27Fixture.LAT_E7, wifi.latE7)
		assertEquals("NEAREST_LOCATION", wifi.provenance.name)
		assertEquals(20L, wifi.observationStamp.sourceSequence)

		val cell = database.cellSampleDao().getChunkBetweenOrdered(
			PopulatedV27Fixture.START_MS,
			PopulatedV27Fixture.END_MS,
			null,
			null,
			10,
		).single()
		assertEquals(987_654_321L, cell.cellId)
		assertEquals(13, cell.networkType)
		assertEquals(-95, cell.signalStrength)
		assertNull(cell.latE7)
		assertNull(cell.lonE7)
		assertEquals("UNKNOWN", cell.provenance.name)
		assertEquals(25L, cell.observationStamp.sourceSequence)

		val pressure = database.pressureSampleDao()
			.getAllBetween(PopulatedV27Fixture.START_MS, PopulatedV27Fixture.END_MS)
			.single()
		assertEquals(1_001.25f, pressure.pressureHpa, 0f)
		assertEquals(8, pressure.sampleCount)
		assertEquals(1_001.0f, pressure.minPressureHpa ?: error("missing minimum"), 0f)
		assertEquals(1_001.5f, pressure.maxPressureHpa ?: error("missing maximum"), 0f)
		assertEquals(30L, pressure.observationStamp.sourceSequence)
		assertEquals("PRESSURE_SENSOR", pressure.observationStamp.capabilityFlags)

		val summary = requireNotNull(database.dailySummaryDao().getByDay(PopulatedV27Fixture.DAY_EPOCH))
		assertEquals(125.5f, summary.totalDistanceM, 0f)
		assertEquals(23, summary.totalSteps)
		assertEquals(60_000L, summary.totalDurationMs)
		val segment = database.sessionSegmentDao()
			.getAllBetween(PopulatedV27Fixture.START_MS, PopulatedV27Fixture.END_MS)
			.single()
		assertEquals(125.5f, segment.distanceM, 0f)
		assertEquals(23, segment.steps)

		assertEquals(
			SourceDestinationOwnerEntity(
				sourceKind = SourceDestinationOwnerEntity.SOURCE_LOCATION,
				destination = SourceDestinationOwnerEntity.DESTINATION_SESSION_LOCATION,
				owner = SourceDestinationOwnerEntity.OWNER_EXISTING_LOCATION_CANONICAL_PIPELINE,
				ownerGeneration =
					SourceDestinationOwnerEntity.INITIAL_EXISTING_LOCATION_GENERATION,
				updatedAtMs = 0L,
			),
			database.sourceDestinationOwnerDao().get(
				SourceDestinationOwnerEntity.SOURCE_LOCATION,
				SourceDestinationOwnerEntity.DESTINATION_SESSION_LOCATION,
			),
		)
		val wal = requireNotNull(database.sourceEventWalDao().getByEventId(PopulatedV27Fixture.WAL_EVENT_ID))
		assertArrayEquals(PopulatedV27Fixture.expectedWalPayload(), wal.payload)
		assertEquals(SourceEventWalEntity.LEGACY_PENDING_CHECKSUM, wal.integrityIdentity)
		assertTrue(wal.hasPendingLegacyPayload())
		assertNull(wal.sourcePolicyRevision)
		assertNull(wal.activityAutomationEpoch)
		assertNull(wal.captureConsentEpoch)
		assertNull(wal.sessionManifestRevision)
		assertNull(wal.lifecycleLeaseGeneration)
		assertEquals(0L, wal.authorizationPurposeEligibilityMask)
		assertNull(wal.deliveryIdentity)
		assertNull(wal.deliveryUnitIndex)
		assertNull(wal.deliveryUnitCount)
		assertNull(wal.observedIntervalStartNanos)
		assertNull(wal.receivedWallTimeMs)

		assertEquals(1, database.pendingSignalDao().countAll())
		assertNotNull(database.importReceiptDao().getJob(PopulatedV27Fixture.IMPORT_JOB_ID))
		assertNotNull(database.importReceiptDao().getEntry(PopulatedV27Fixture.IMPORT_JOB_ID, "entry-1"))
		val legacyRegistration = requireNotNull(
			database.sourceProjectionStateDao().registration("location-domain", 1),
		)
		assertEquals("LEGACY_V27_PENDING", legacyRegistration.status)
		assertNotNull(database.sourceProjectionStateDao().checkpoint("location-domain", 1))
		assertEquals(1, database.sourceProjectionStateDao().pendingOutbox(10).size)

		val legacyDrain = requireNotNull(database.legacyV27ProjectionDrainDao().get())
		assertEquals(1L, legacyDrain.cutoffAdmissionOrdinal)
		assertEquals(7L, legacyDrain.collectedDataEpoch)
		assertEquals(LegacyV27ProjectionDrainEntity.STATUS_PENDING, legacyDrain.status)
		assertEquals(0L, legacyDrain.leaseGeneration)
		assertNull(legacyDrain.ownerBootId)
		assertNull(legacyDrain.ownerToken)
		assertNull(legacyDrain.leaseExpiresElapsedNanos)
		assertEquals(2L, database.legacyV27ProjectionDrainDao().liveActivationOrdinal())
		assertEquals(1L, database.legacyV27ProjectionDrainDao().minimumPendingOrdinal())
		val targets = database.legacyV27ProjectionDrainDao().targets()
		assertEquals(
			setOf(
				"activity-automation",
				"event-tracking-frame",
				"explicit-tracking-joins",
				"location-domain",
			),
			targets.map { it.projectionId }.toSet(),
		)
		val locationTarget = targets.single { it.projectionId == "location-domain" }
		assertEquals(0L, locationTarget.initialCheckpointOrdinal)
		assertEquals(0L, locationTarget.lastCompletedOrdinal)
		assertEquals(1L, locationTarget.requiredThroughOrdinal)
		assertEquals("ACTIVE", locationTarget.initialRegistrationStatus)
		assertTrue(targets.filterNot { it.projectionId == "location-domain" }.all {
			it.initialRegistrationStatus == "NOT_REGISTERED_AT_MIGRATION"
		})
	}

	private suspend fun assertFailClosedAuthorityAndNoGhostRuntime(database: AppDatabase) {
		val automationEpoch = requireNotNull(database.activityAutomationEpochDao().current())
		assertEquals(1L, automationEpoch.epoch)
		assertFalse(automationEpoch.automaticControlEnabled)
		assertFalse(automationEpoch.lockSuppressed)
		assertFalse(automationEpoch.powerSaverSuppressed)
		val authority = requireNotNull(database.sourcePolicyDao().authority())
		assertEquals("UNINITIALIZED", authority.bootstrapState)
		assertEquals(0L, authority.currentPolicyRevision)
		assertTrue(database.sourcePolicyDao().currentPolicies().isEmpty())
		assertTrue(database.sourcePolicyDao().policiesAtRevision(0).isEmpty())
		assertTrue(database.sourcePolicyDao().consentHistory(1, "SESSION_CAPTURE").isEmpty())
		assertTrue(database.sourceBrokerDao().currentDemands(PopulatedV27Fixture.LOGICAL_TRACKING_ID).isEmpty())
		assertNull(database.sourceBrokerDao().currentPhysicalRegistration(1))
		assertNull(database.sourceSessionDao().activeSession())

		val session = requireNotNull(database.sourceSessionDao().session(PopulatedV27Fixture.LOGICAL_TRACKING_ID))
		assertEquals("FINALIZED", session.state)
		assertEquals(V28_MIGRATION_INTERRUPTION_REASON, session.failureCode)
		assertNull(session.completedAtMs)
		assertNull(session.currentServiceRunId)
		assertTrue(database.sourceSessionDao().manifests(session.logicalTrackingId).isEmpty())
		assertTrue(database.sourceSessionDao().manifestsForServiceRun(PopulatedV27Fixture.SERVICE_RUN_ID).isEmpty())
		assertTrue(database.sourceSessionDao().lifecycleIntents(session.logicalTrackingId).isEmpty())
		val legacyCompleteness = database.sourceSessionDao()
			.legacyUnattributedCompleteness(session.logicalTrackingId)
			.single()
		assertEquals(LEGACY_V27_UNATTRIBUTED_SERVICE_RUN_ID, legacyCompleteness.serviceRunId)
		assertTrue(
			database.sourceSessionDao()
				.completenessForServiceRun(session.logicalTrackingId, PopulatedV27Fixture.SERVICE_RUN_ID)
				.isEmpty(),
		)

		val service = requireNotNull(database.sourceSessionDao().serviceRun(PopulatedV27Fixture.SERVICE_RUN_ID))
		assertEquals("FINALIZED", service.state)
		assertEquals("AUTOMATIC_BACKGROUND_START", service.startOrigin)
		assertEquals(V28_MIGRATION_INTERRUPTION_REASON, service.completionReason)
		assertEquals(V28_MIGRATION_INTERRUPTION_REASON, service.runtimeFailureCode)
		assertNull(service.completedAtMs)
		assertTrue(database.sourceSessionDao().incompleteServiceRuns(session.logicalTrackingId).isEmpty())
		assertNull(database.trackerRunDao().getActiveRun())
		assertEquals(
			0,
			database.trackerRunDao().closeOpenRuns(PopulatedV27Fixture.END_MS + 1),
		)
		val trackerRun = database.trackerRunDao().getAllBetween(
			PopulatedV27Fixture.START_MS,
			PopulatedV27Fixture.END_MS,
		).single()
		assertNull(trackerRun.endTimeMs)
		assertTrue(trackerRun.legacyRuntimeFenced)
		assertFalse(trackerRun.userInitiated)
	}

	private fun assertForeignKeysEnabled(database: AppDatabase) {
		database.openHelper.writableDatabase.query("PRAGMA foreign_keys").use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals(1L, cursor.getLong(0))
		}
	}

	@Suppress("LongMethod") // One migration assertion enumerates every collected-data table.
	private suspend fun assertCollectedRowsDeleted(database: AppDatabase) {
		assertEquals(0L, database.locationSampleDao().countAll())
		assertEquals(0L, database.locationObservationDao().countAll())
		assertTrue(database.locationProjectionDao()
			.observations(PopulatedV27Fixture.LOGICAL_TRACKING_ID).isEmpty())
		assertTrue(database.locationProjectionDao()
			.points(PopulatedV27Fixture.LOGICAL_TRACKING_ID).isEmpty())
		assertTrue(database.stepIntervalDao()
			.getAllBetween(PopulatedV27Fixture.START_MS, PopulatedV27Fixture.END_MS).isEmpty())
		assertEquals(0L, database.stepFactRevisionDao().countAll())
		assertEquals(0L, database.ambientStepsFactRevisionDao().countAll())
		assertEquals(0L, database.ambientStepsImportStateDao().countCursors())
		assertEquals(0L, database.ambientStepsImportStateDao().countGaps())
		assertEquals(0L, database.ambientStepsImportStateDao().countAuthorityTransitions())
		assertEquals(0L, database.stepsGoalEffectDao().countAll())
		// Payload-free prior/original portable deletion authority survives full clear and reopen.
		assertEquals(1L, database.sourceDeletionFenceDao().countAll())
		assertTrue(database.activitySnapshotDao()
			.getAllBetween(PopulatedV27Fixture.START_MS, PopulatedV27Fixture.END_MS).isEmpty())
		assertTrue(database.wifiObservationDao().getChunkBetweenOrdered(
			PopulatedV27Fixture.START_MS,
			PopulatedV27Fixture.END_MS,
			null,
			null,
			10,
		).isEmpty())
		assertTrue(database.cellSampleDao().getChunkBetweenOrdered(
			PopulatedV27Fixture.START_MS,
			PopulatedV27Fixture.END_MS,
			null,
			null,
			10,
		).isEmpty())
		assertEquals(
			0,
			database.pressureSampleDao().countBetween(
				PopulatedV27Fixture.START_MS,
				PopulatedV27Fixture.END_MS,
			),
		)
		assertNull(database.dailySummaryDao().getByDay(PopulatedV27Fixture.DAY_EPOCH))
		assertEquals(0L, database.sourceEventWalDao().countAll())
		assertTrue(database.sourceProjectionStateDao().activeProductLanes().isEmpty())
		assertNull(database.legacyV27ProjectionDrainDao().get())
		assertTrue(database.legacyV27ProjectionDrainDao().targets().isEmpty())
		assertEquals(0, database.pendingSignalDao().countAll())
		assertEquals(0, database.quarantinedSignalDao().countAll())
		assertNull(database.importReceiptDao().getJob(PopulatedV27Fixture.IMPORT_JOB_ID))
		assertNull(database.sourceSessionDao().session(PopulatedV27Fixture.LOGICAL_TRACKING_ID))
		assertNull(database.sourceSessionDao().serviceRun(PopulatedV27Fixture.SERVICE_RUN_ID))
		assertNull(database.trackerRunDao().getActiveRun())
		assertTrue(database.trackerRunDao().getAllBetween(
			PopulatedV27Fixture.START_MS,
			PopulatedV27Fixture.END_MS,
		).isEmpty())
		val evidenceState = requireNotNull(database.sourceEvidenceStateDao().get())
		assertEquals(8L, evidenceState.collectedDataEpoch)
		// Full deletion cannot weaken a previously established retention floor.
		assertEquals(123_456L, evidenceState.retainedFromMs)
		assertEquals(1L, evidenceState.deletedSourceEventHighWaterOrdinal)
		assertEquals(1L, requireNotNull(database.activityAutomationEpochDao().current()).epoch)
		val activityOwner = requireNotNull(
			database.sourceDestinationOwnerDao().get(2, "SESSION_ACTIVITY"),
		)
		assertEquals("LEGACY_ACTIVITY_SNAPSHOT", activityOwner.owner)
		assertEquals(1L, activityOwner.ownerGeneration)
		val owner = requireNotNull(database.sourceDestinationOwnerDao().get(3, "SESSION_STEPS"))
		assertEquals("LEGACY_STEP_INTERVAL", owner.owner)
		assertEquals(1L, owner.ownerGeneration)
		val ambientOwner = requireNotNull(
			database.sourceDestinationOwnerDao().get(3, "AMBIENT_STEPS"),
		)
		assertEquals("AMBIENT_STEPS_FACTS", ambientOwner.owner)
		assertEquals(1L, ambientOwner.ownerGeneration)
		val pressureOwner = requireNotNull(
			database.sourceDestinationOwnerDao().get(4, "SESSION_PRESSURE"),
		)
		assertEquals("LEGACY_PRESSURE_SAMPLE", pressureOwner.owner)
		assertEquals(1L, pressureOwner.ownerGeneration)
		assertEquals(0L, database.pressureFactRevisionDao().count())
		assertEquals(0L, database.cellCapturedFactDao().revisionCount())
		assertEquals(0L, database.cellCapturedFactDao().cursorCount())
		assertEquals(0L, database.cellCapturedFactDao().deletionGenerationCount())
		assertEquals(0L, database.wifiCapturedFactDao().revisionCount())
		assertEquals(0L, database.wifiCapturedFactDao().cursorCount())
		assertEquals(0L, database.wifiCapturedFactDao().deletionGenerationCount())
		assertEquals(0L, database.importedWifiDao().entryRevisionCount())
		assertEquals(0L, database.importedWifiDao().receiptCount())
		assertEquals(0L, database.importedWifiDao().runCount())
		assertEquals(0L, database.importedWifiDao().runZoneCount())
		assertEquals(0L, database.importedWifiDao().observationCount())
		assertEquals(0L, database.importedWifiDao().entryDeletionCount())
		assertEquals(0L, database.importedWifiDao().deletionGenerationCount())
	}

	private suspend fun seedMigratedAmbientStepsFactRevision(
		database: AppDatabase,
		cursor: AmbientStepsImportCursorEntity,
		initialAuthorizationFingerprint: String,
	) {
		val windowStartTimeMs = 200_000L
		val windowEndTimeMs = 201_000L
		val logicalFactId = AmbientStepsFactIntegrity.logicalFactId(
			provider = cursor.provider,
			registrationGeneration = cursor.registrationGeneration,
			continuitySegmentGeneration = 1L,
			sourceInstanceId = cursor.sourceInstanceId,
			windowStartTimeMs = windowStartTimeMs,
			structuralEpochDay = 0L,
			storedZoneId = "UTC",
			collectedDataEpoch = cursor.collectedDataEpoch,
		)
		val unsigned = AmbientStepsFactRevisionEntity(
			logicalFactId = logicalFactId,
			semanticRevision = 1L,
			mutationId = AmbientStepsFactIntegrity.mutationId(
				logicalFactId = logicalFactId,
				semanticRevision = 1L,
				operation = AmbientStepsFactRevisionEntity.OPERATION_UPSERT,
			),
			writerId = AmbientStepsFactRevisionEntity.WRITER_ID,
			writerVersion = AmbientStepsFactRevisionEntity.WRITER_VERSION,
			writerOwnerGeneration = 1L,
			operation = AmbientStepsFactRevisionEntity.OPERATION_UPSERT,
			originKind = AmbientStepsFactRevisionEntity.ORIGIN_PROVIDER_AGGREGATE,
			provider = cursor.provider,
			registrationGeneration = cursor.registrationGeneration,
			continuitySegmentGeneration = 1L,
			sourceInstanceId = cursor.sourceInstanceId,
			authorizationRevision = 1L,
			authorizationFingerprint = initialAuthorizationFingerprint,
			windowStartTimeMs = windowStartTimeMs,
			windowEndTimeMs = windowEndTimeMs,
			observedAtMs = windowEndTimeMs,
			structuralEpochDay = 0L,
			storedZoneId = "UTC",
			structuralDayStartTimeMs = 0L,
			structuralDayEndTimeMs = 86_400_000L,
			stepCount = 0L,
			purpose = AmbientStepsFactRevisionEntity.PURPOSE_AMBIENT_PRODUCT,
			sourcePolicyRevision = 1L,
			ambientConsentEpoch = 1L,
			collectedDataEpoch = cursor.collectedDataEpoch,
			scopeDeletionGeneration = 0L,
			effectChecksum = "0".repeat(64),
			appliedAtMs = windowEndTimeMs,
			retentionScope = cursor.retentionScope,
			retentionPolicyId = cursor.retentionPolicyId,
			retentionApprovalRevision = 1L,
		)
		val fact = unsigned.copy(effectChecksum = AmbientStepsFactIntegrity.effectChecksum(unsigned))
		assertTrue(database.ambientStepsFactRevisionDao().insert(fact) != -1L)
	}

	// Keep the migrated Steps cursor, original process gap and matching authority-transition fixture together.
	@Suppress("LongMethod")
	private suspend fun seedMigratedAmbientStepsImportState(database: AppDatabase) {
		val provider = AmbientStepsImportCursorEntity.PROVIDER_HEALTH_CONNECT_MOBILE_STEPS
		val registration = ProviderRegistrationGenerationEntity(
			sourceKind = SourceDestinationOwnerEntity.SOURCE_STEPS,
			registrationGeneration = 1L,
			sourceInstanceId = "ambient-migration-instance",
			ownerScope = SourceProviderPurposeScope.exactOwnerScope(
				SourceDestinationOwnerEntity.SOURCE_STEPS,
				SourceBrokerPurpose.MASK_AMBIENT_PRODUCT,
			),
			clockDomainId = "boot-v28",
			physicalConfigurationFingerprint = "ambient-steps-provider:v1:mechanism=$provider",
			collectedDataEpoch = 7L,
			providerResidency = ProviderRegistrationGenerationEntity.RESIDENCY_SYSTEM_REARMABLE,
			providerProcessIncarnationId = null,
			status = ProviderRegistrationGenerationEntity.STATUS_ACTIVE,
			reservedAtMs = 198_999L,
			reservedElapsedRealtimeNanos = 2_000L,
			acceptedAtMs = 198_999L,
			acceptedElapsedRealtimeNanos = 2_000L,
			retiredAtMs = null,
			retiredElapsedRealtimeNanos = null,
			failureCode = null,
		)
		database.sourceBrokerDao().insertRegistration(registration)
		val acceptedAtMs = requireNotNull(registration.acceptedAtMs)
		val transitionEffectiveAtMs = 204_001L
		val transitionElapsedNanos = 6_000_000_000L
		val initial = seedAmbientStepsAuthorization(
			database, registration, 1L, effectiveAtMs = 198_998L, effectiveElapsedNanos = 1_000L,
		)
		val current = seedAmbientStepsAuthorization(
			database, registration, 2L, transitionEffectiveAtMs, transitionElapsedNanos,
		)
		database.sourceBrokerDao().retireConsumerExceptDemand(
			AMBIENT_STEPS_CONSUMER_ID, requireNotNull(current.demandId), registration.clockDomainId,
			transitionElapsedNanos, transitionEffectiveAtMs,
		)
		val boundary = AmbientStepsImportCursorEntity.privacyFloorTimeMs(acceptedAtMs, transitionEffectiveAtMs)
		val observedAtMs = 206_000L
		val cursor = AmbientStepsImportCursorEntity(
			registrationGeneration = registration.registrationGeneration,
			provider = provider,
			sourceInstanceId = registration.sourceInstanceId,
			registrationClockDomainId = registration.clockDomainId,
			registrationAcceptedAtMs = acceptedAtMs,
			registrationAcceptedElapsedRealtimeNanos = requireNotNull(registration.acceptedElapsedRealtimeNanos),
			authorizationRevision = 2L,
			authorizationFingerprint = current.authorizationFingerprint,
			authorizationEffectiveBootId = registration.clockDomainId,
			authorizationEffectiveElapsedRealtimeNanos = transitionElapsedNanos,
			authorizationEffectiveWallTimeMs = transitionEffectiveAtMs,
			sourcePolicyRevision = 2L,
			ambientConsentEpoch = 2L,
			collectedDataEpoch = registration.collectedDataEpoch,
			eligibleFromTimeMs = boundary,
			continuitySegmentGeneration = 3L,
			segmentStartTimeMs = boundary,
			importedThroughTimeMs = boundary,
			lastObservedAtMs = observedAtMs,
			lastObservedBootId = registration.clockDomainId,
			lastObservedZoneId = "UTC",
			lastGapSequence = 1L,
			authorityTransitionSequence = 1L,
			cursorRevision = 3L,
			status = AmbientStepsImportCursorEntity.STATUS_ACTIVE,
			updatedAtMs = observedAtMs,
			retentionScope = AmbientStepsRetentionAuthorityEntity.SCOPE_LIVE_AMBIENT,
			retentionPolicyId = AMBIENT_STEPS_RETENTION_POLICY_ID,
			retentionApprovalRevision = 2L,
		)
		assertTrue(database.ambientStepsImportStateDao().insertCursor(cursor) != -1L)

		val gapStartTimeMs = 202_000L
		val gapEndTimeMs = 204_000L
		val gapId = AmbientStepsImportGapIntegrity.gapId(
			registrationGeneration = cursor.registrationGeneration,
			gapSequence = 1L,
			provider = provider,
			sourceInstanceId = cursor.sourceInstanceId,
			reason = AmbientStepsImportGapEntity.REASON_PROCESS_ABSENCE,
			gapStartTimeMs = gapStartTimeMs,
			gapEndTimeMs = gapEndTimeMs,
			predecessorRegistrationGeneration = null,
			predecessorProvider = null,
			previousClockDomainId = cursor.registrationClockDomainId,
			nextClockDomainId = cursor.registrationClockDomainId,
			previousZoneId = "UTC",
			nextZoneId = "UTC",
			collectedDataEpoch = cursor.collectedDataEpoch,
		)
		assertTrue(
			database.ambientStepsImportStateDao().insertGap(
				AmbientStepsImportGapEntity(
					gapId = gapId,
					registrationGeneration = cursor.registrationGeneration,
					gapSequence = 1L,
					provider = provider,
					sourceInstanceId = cursor.sourceInstanceId,
					reason = AmbientStepsImportGapEntity.REASON_PROCESS_ABSENCE,
					gapStartTimeMs = gapStartTimeMs,
					gapEndTimeMs = gapEndTimeMs,
					predecessorRegistrationGeneration = null,
					predecessorProvider = null,
					previousClockDomainId = cursor.registrationClockDomainId,
					nextClockDomainId = cursor.registrationClockDomainId,
					previousZoneId = "UTC",
					nextZoneId = "UTC",
					collectedDataEpoch = cursor.collectedDataEpoch,
					recordedAtMs = gapEndTimeMs,
				),
			) != -1L,
		)

		val transitionSequence = 1L
		val initialFingerprint = initial.authorizationFingerprint
		val currentFingerprint = current.authorizationFingerprint
		assertTrue(
			database.ambientStepsImportStateDao().insertAuthorityTransition(
				AmbientStepsImportAuthorityTransitionEntity(
					transitionId = AmbientStepsImportAuthorityTransitionIntegrity.transitionId(
						cursor.registrationGeneration, transitionSequence, provider, cursor.sourceInstanceId,
						cursor.collectedDataEpoch, 2L, 3L, 1L, initialFingerprint, 1L, 1L, 2L, currentFingerprint,
						cursor.registrationClockDomainId, transitionElapsedNanos, transitionEffectiveAtMs, 2L, 2L,
						acceptedAtMs, boundary,
					),
					registrationGeneration = cursor.registrationGeneration,
					transitionSequence = transitionSequence,
					provider = provider,
					sourceInstanceId = cursor.sourceInstanceId,
					collectedDataEpoch = cursor.collectedDataEpoch,
					fromContinuitySegmentGeneration = 2L,
					toContinuitySegmentGeneration = 3L,
					fromAuthorizationRevision = 1L,
					fromAuthorizationFingerprint = initialFingerprint,
					fromSourcePolicyRevision = 1L,
					fromAmbientConsentEpoch = 1L,
					toAuthorizationRevision = 2L,
					toAuthorizationFingerprint = currentFingerprint,
					toAuthorizationEffectiveBootId = cursor.registrationClockDomainId,
					toAuthorizationEffectiveElapsedRealtimeNanos = transitionElapsedNanos,
					toAuthorizationEffectiveWallTimeMs = transitionEffectiveAtMs,
					toSourcePolicyRevision = 2L,
					toAmbientConsentEpoch = 2L,
					registrationAcceptedAtMs = acceptedAtMs,
					effectiveBoundaryTimeMs = boundary,
					recordedAtMs = observedAtMs,
				),
			) != -1L,
		)
		seedMigratedAmbientStepsFactRevision(database, cursor, initialFingerprint)
	}

	// Each consent phase has its own persisted demand, policy and retention approval.
	@Suppress("LongMethod")
	private suspend fun seedAmbientStepsAuthorization(
		database: AppDatabase,
		registration: ProviderRegistrationGenerationEntity,
		revision: Long,
		effectiveAtMs: Long,
		effectiveElapsedNanos: Long,
	): SourceAuthorizationEntity {
		val bootId = registration.clockDomainId
		val policy = SourcePolicyEntity(
			policyRevision = revision,
			sourceKind = registration.sourceKind,
			enabled = false,
			qosCode = 0,
			locationMinTimeSeconds = null,
			locationMinDistanceMeters = null,
			locationRequiredAccuracyMeters = null,
			capturePersistenceEligible = false,
			controlPersistenceEligible = false,
			ambientPersistenceEligible = true,
			captureConsentEpoch = null,
			controlConsentEpoch = null,
			ambientConsentEpoch = revision,
			effectiveBootId = bootId,
			effectiveElapsedRealtimeNanos = effectiveElapsedNanos,
			effectiveWallTimeMs = effectiveAtMs,
			changeReason = "Ambient Steps migration fixture",
		)
		val purpose = SourceBrokerPurpose.AMBIENT_PRODUCT
		database.sourcePolicyDao().insertPolicies(listOf(policy))
		database.sourcePolicyDao().insertConsentEpochs(listOf(
			SourceConsentEpochEntity(
				sourceKind = registration.sourceKind,
				purpose = purpose,
				epoch = revision,
				eligible = true,
				persistenceEligible = true,
				policyRevision = revision,
				effectiveBootId = bootId,
				effectiveElapsedRealtimeNanos = effectiveElapsedNanos,
				effectiveWallTimeMs = effectiveAtMs,
				changeReason = policy.changeReason,
			),
		))
		database.ambientStepsFactRevisionDao().insertRetentionAuthority(
			AmbientStepsRetentionAuthorityIntegrity.create(
				scope = AmbientStepsRetentionAuthorityEntity.SCOPE_LIVE_AMBIENT,
				approvalRevision = revision,
				state = AmbientStepsRetentionAuthorityEntity.STATE_ACTIVE,
				opaquePolicyId = AMBIENT_STEPS_RETENTION_POLICY_ID,
				sourcePolicyRevision = revision,
				ambientConsentEpoch = revision,
				collectedDataEpoch = registration.collectedDataEpoch,
				effectiveBootId = bootId,
				effectiveElapsedRealtimeNanos = effectiveElapsedNanos,
				effectiveWallTimeMs = effectiveAtMs,
			),
		)
		val demand = SourceDemandEntity(
			demandId = "ambient-migration-demand-$revision",
			consumerId = AMBIENT_STEPS_CONSUMER_ID,
			sourceKind = registration.sourceKind,
			purpose = purpose,
			logicalTrackingId = null,
			serviceRunId = null,
			manifestRevision = null,
			lifecycleLeaseGeneration = null,
			sourcePolicyRevision = revision,
			consentEpoch = revision,
			persistenceEligible = true,
			qosCode = policy.qosCode,
			maximumAgeMs = 0L,
			desiredLatencyMs = 0L,
			requestedBootId = bootId,
			requestedElapsedRealtimeNanos = effectiveElapsedNanos,
			requestedAtMs = effectiveAtMs,
			status = SourceDemandEntity.STATUS_ACTIVE,
			retireBootId = null,
			retireElapsedRealtimeNanos = null,
			retiredAtMs = null,
			liveAmbientRetentionPolicyId = AMBIENT_STEPS_RETENTION_POLICY_ID,
			liveAmbientRetentionApprovalRevision = revision,
		)
		val authorizations = SourceBrokerAuthorization.rows(
			sourceKind = registration.sourceKind,
			registrationGeneration = registration.registrationGeneration,
			authorizationRevision = revision,
			demands = listOf(demand),
			effectiveBootId = bootId,
			effectiveElapsedRealtimeNanos = effectiveElapsedNanos,
			effectiveWallTimeMs = effectiveAtMs,
		)
		database.sourceBrokerDao().insertDemands(listOf(demand))
		database.sourceBrokerDao().insertAuthorizations(authorizations)
		return authorizations.single()
	}

	private suspend fun seedMigratedStepFactRevision(database: AppDatabase) {
		val interval = database.stepIntervalDao()
			.getAllBetween(PopulatedV27Fixture.START_MS, PopulatedV27Fixture.END_MS)
			.first()
		val inserted = database.stepFactRevisionDao().insert(
			StepFactRevisionEntity(
				logicalFactId = "migration-step-fact",
				semanticRevision = 1L,
				mutationId = "migration-step-mutation",
				stepIntervalId = interval.id,
				sourceEventId = "migration-step-event",
				sourceAdmissionOrdinal = 1L,
				originKind = StepFactRevisionEntity.ORIGIN_LIVE_WAL,
				originIdentity = "migration-step-event",
				writerProjectionId = "steps-session-facts",
				writerProjectionVersion = 1,
				writerBindingGeneration = 1L,
				operation = StepFactRevisionEntity.OPERATION_UPSERT,
				intervalStartTimeMs = interval.startTimeMs,
				intervalEndTimeMs = interval.endTimeMs,
				intervalStartElapsedRealtimeNanos = 1_000_000_000L,
				intervalEndElapsedRealtimeNanos = 2_000_000_000L,
				clockDomainId = "boot-v27",
				bootClockDomainId = "boot-v27",
				cumulativeStepCountStart = interval.sensorValueStart.toLong(),
				cumulativeStepCountEnd = interval.sensorValueEnd.toLong(),
				wallTimeUncertaintyMs = 0L,
				coverageKind = StepFactRevisionEntity.COVERAGE_COVERED,
				effectiveStepCount = interval.stepCount.toLong(),
				logicalTrackingId = PopulatedV27Fixture.LOGICAL_TRACKING_ID,
				serviceRunId = PopulatedV27Fixture.SERVICE_RUN_ID,
				purpose = StepFactRevisionEntity.PURPOSE_SESSION_CAPTURE,
				manifestRevision = 1L,
				sourcePolicyRevision = 1L,
				captureConsentEpoch = 1L,
				collectedDataEpoch = 7L,
				scopeDeletionGeneration = 0L,
				effectChecksum = "migration-step-effect",
				appliedAtMs = PopulatedV27Fixture.END_MS,
			),
		)
		assertTrue(inserted != -1L)
	}

	private suspend fun seedMigratedPressureFactRevision(database: AppDatabase) {
		val inserted = database.pressureFactRevisionDao().insert(
			PressureFactRevisionEntity(
				logicalFactId = "pressure-session-facts:migration-pressure-event",
				semanticRevision = 1L,
				mutationId = "migration-pressure-mutation",
				sourceEventId = "migration-pressure-event",
				sourceAdmissionOrdinal = 2L,
				writerProjectionId = SourceDestinationOwnerEntity.PRESSURE_FACT_PROJECTION_ID,
				writerProjectionVersion = SourceDestinationOwnerEntity.PRESSURE_FACT_PROJECTION_VERSION,
				writerBindingGeneration = SourceDestinationOwnerEntity.PRESSURE_FACT_BINDING_GENERATION,
				payloadVersion = PressureFactRevisionEntity.QUALIFIED_PRESSURE_PAYLOAD_VERSION,
				intervalStartTimeMs = PopulatedV27Fixture.END_MS - 150L,
				intervalEndTimeMs = PopulatedV27Fixture.END_MS,
				windowStartElapsedRealtimeNanos = 1_000_000_000L,
				windowEndElapsedRealtimeNanos = 1_150_000_000L,
				clockDomainId = "boot-v28",
				wallTimeUncertaintyMs = 0L,
				sampleCount = 4,
				meanHectopascals = 1_001.5,
				sumSquaredDeviations = 5.0,
				minimumHectopascals = 1_000f,
				maximumHectopascals = 1_003f,
				firstProviderSequence = 1L,
				lastProviderSequence = 4L,
				firstHectopascals = 1_000f,
				lastHectopascals = 1_003f,
				slopeHectopascalsPerSecond = 20.0,
				rSquared = 1.0,
				sensorAccuracy = PressureFactRevisionEntity.SENSOR_ACCURACY_HIGH,
				effectiveSamplePeriodMicros = 50_000,
				effectiveMaximumReportLatencyMicros = 200_000,
				targetWindowDurationNanos = 200_000_000L,
				expectedSampleCount = 4,
				maximumInterSampleGapNanos = 50_000_000L,
				closureKind = PressureFactRevisionEntity.CLOSURE_TARGET_ELAPSED,
				qualification = PressureFactRevisionEntity.QUALIFICATION_COMPLETE,
				sourceQualityFlags = 0L,
				sourceQualityConfidence = 1f,
				logicalTrackingId = PopulatedV27Fixture.LOGICAL_TRACKING_ID,
				serviceRunId = PopulatedV27Fixture.SERVICE_RUN_ID,
				purpose = PressureFactRevisionEntity.PURPOSE_SESSION_CAPTURE,
				manifestRevision = 1L,
				sourcePolicyRevision = 1L,
				captureConsentEpoch = 1L,
				collectedDataEpoch = 7L,
				effectChecksum = "migration-pressure-effect",
				appliedAtMs = PopulatedV27Fixture.END_MS,
			),
		)
		assertTrue(inserted != -1L)
	}

	private suspend fun seedMigratedDeletionFence(database: AppDatabase) {
		database.sourceDeletionFenceDao().upsert(
			SourceDeletionFenceEntity.createLogicalServiceRun(
				sourceKind = SourceDestinationOwnerEntity.SOURCE_STEPS,
				purpose = StepFactRevisionEntity.PURPOSE_SESSION_CAPTURE,
				logicalTrackingId = PopulatedV27Fixture.LOGICAL_TRACKING_ID,
				serviceRunId = PopulatedV27Fixture.SERVICE_RUN_ID,
				fenceGeneration = 1L,
				collectedDataEpoch = 7L,
				deletedAtMs = PopulatedV27Fixture.END_MS,
			),
		)
	}

	private fun assertTableCount(database: SupportSQLiteDatabase, table: String, expected: Long) {
		database.query("SELECT COUNT(*) FROM $table").use { cursor ->
			assertTrue(cursor.moveToFirst())
			assertEquals(table, expected, cursor.getLong(0))
		}
	}

	private fun assertIndexColumns(
		database: SupportSQLiteDatabase,
		indexName: String,
		expected: List<String>,
	) {
		val actual = buildList {
			database.query("PRAGMA index_info('$indexName')").use { cursor ->
				val nameColumn = cursor.getColumnIndexOrThrow("name")
				while (cursor.moveToNext()) add(cursor.getString(nameColumn))
			}
		}
		assertEquals(indexName, expected, actual)
	}

	private fun openProductionDatabase(): AppDatabase = AppDatabase.fileBuilder(
		context,
		TEST_DATABASE,
	)
		.openHelperFactory(SQLiteXSupportSQLiteOpenHelperFactory())
		.allowMainThreadQueries()
		.build()

	private companion object {
		const val AMBIENT_STEPS_CONSUMER_ID = "ambient-migration-consumer"
		const val AMBIENT_STEPS_RETENTION_POLICY_ID = "test-retention"
		const val TEST_DATABASE = "migration-27-28-populated"
		const val UNSUPPORTED_PROJECTION_TEST_DATABASE = "migration-27-28-unsupported-projection"
		const val PRUNED_WAL_TEST_DATABASE = "migration-27-28-pruned-wal"
		const val OUTBOX_ONLY_TEST_DATABASE = "migration-27-28-outbox-only"
		const val OUTBOX_BOUNDARY_TEST_DATABASE = "migration-27-28-outbox-boundary"
		const val EVENT_FRAME_CHECKPOINT_TEST_DATABASE = "migration-27-28-event-frame-checkpoint"
		const val EVENT_FRAME_ACTIVATION_TEST_DATABASE = "migration-27-28-event-frame-activation"
		const val PRESERVED_FAILURE_TEST_DATABASE = "migration-27-28-preserved-failure"
		const val EXISTING_SESSION_FAILURE = "V27_PROVIDER_REJECTED"
		const val EXISTING_COMPLETION_REASON = "V27_RUNTIME_STOP_REQUESTED"
	}
}
