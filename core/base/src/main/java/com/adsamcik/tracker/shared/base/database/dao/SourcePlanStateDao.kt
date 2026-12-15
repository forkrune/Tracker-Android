package com.adsamcik.tracker.shared.base.database.dao

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.adsamcik.tracker.shared.base.database.data.AcquisitionPlanRevisionEntity
import com.adsamcik.tracker.shared.base.database.data.LocationRegistrationPlanEntity
import com.adsamcik.tracker.shared.base.database.data.SourceAppliedPlanStateEntity
import com.adsamcik.tracker.shared.base.database.data.SourceDesiredPlanEntity

@Dao
interface SourcePlanStateDao {
	@Insert(onConflict = OnConflictStrategy.ABORT)
	suspend fun insertRevision(entity: AcquisitionPlanRevisionEntity)

	@Insert(onConflict = OnConflictStrategy.ABORT)
	suspend fun insertDesiredPlans(entities: List<SourceDesiredPlanEntity>)

	@Insert(onConflict = OnConflictStrategy.REPLACE)
	suspend fun saveAppliedState(entity: SourceAppliedPlanStateEntity)

	@Query("SELECT * FROM acquisition_plan_revision WHERE revision = :revision")
	suspend fun revision(revision: Long): AcquisitionPlanRevisionEntity?

	@Query("SELECT * FROM acquisition_plan_revision ORDER BY revision DESC LIMIT 1")
	suspend fun latestRevision(): AcquisitionPlanRevisionEntity?

	@Query("SELECT * FROM source_desired_plan WHERE revision = :revision ORDER BY source_kind")
	suspend fun desiredPlans(revision: Long): List<SourceDesiredPlanEntity>

	/** Exact immutable source plan; unlike applied state this row is never replaced by reconfigure. */
	@Query(
		"SELECT * FROM source_desired_plan WHERE revision = :revision " +
			"AND source_kind = :sourceKind LIMIT 1",
	)
	suspend fun desiredPlan(revision: Long, sourceKind: Int): SourceDesiredPlanEntity?

	/** Immutable desired plan and, when needed, the actual request for the exact registration grant. */
	@Query("""
		SELECT desired.*, header.source_policy_revision AS header_policy_revision,
			actual.registration_generation AS actual_registration_generation,
			actual.source_instance_id AS actual_source_instance_id,
			actual.configuration_revision AS actual_configuration_revision,
			actual.authorization_revision AS actual_authorization_revision,
			actual.physical_configuration_fingerprint AS actual_physical_configuration_fingerprint,
			actual.payload_version AS actual_payload_version,
			actual.payload_checksum AS actual_payload_checksum,
			actual.payload AS actual_payload,
			actual.effect_checksum AS actual_effect_checksum
		FROM acquisition_plan_revision header
		JOIN source_desired_plan desired ON desired.revision = header.revision AND desired.source_kind = :sourceKind
		LEFT JOIN location_registration_plan actual
			ON :includeActual AND actual.registration_generation = :registrationGeneration
			AND actual.configuration_revision = header.revision
			AND actual.authorization_revision = :authorizationRevision
		WHERE header.revision = :revision
	""")
	suspend fun capturePlan(
		revision: Long,
		sourceKind: Int,
		registrationGeneration: Long,
		authorizationRevision: Long,
		includeActual: Boolean,
	): LocationCapturePlanRow?

	/** Current physical-session snapshot only; this table is not per-revision history. */
	@Query("SELECT * FROM source_applied_plan_state ORDER BY source_kind")
	suspend fun appliedStates(): List<SourceAppliedPlanStateEntity>

	/**
	 * Reads `source_applied_plan_state` rows. Query conditions include `desired_revision =
	 * :desiredRevision`. Orders by `source_kind`.
	 */
	@Query(
		"SELECT * FROM source_applied_plan_state WHERE desired_revision = :desiredRevision " +
			"ORDER BY source_kind",
	)
	suspend fun appliedStates(desiredRevision: Long): List<SourceAppliedPlanStateEntity>

	@Query("UPDATE acquisition_plan_revision SET status = :status WHERE revision = :revision")
	suspend fun updateRevisionStatus(revision: Long, status: String): Int

	/**
	 * Deletes `source_applied_plan_state` rows matching the supplied scope. Query conditions include
	 * `source_kind NOT IN (:sourceKinds)`. Returns the affected row count.
	 */
	@Query("DELETE FROM source_applied_plan_state WHERE source_kind NOT IN (:sourceKinds)")
	suspend fun deleteAppliedStatesOutside(sourceKinds: Collection<Int>): Int

	@Query("DELETE FROM source_applied_plan_state")
	fun deleteAllAppliedStates()

	@Query("DELETE FROM source_desired_plan")
	fun deleteAllDesiredPlans()

	@Query("DELETE FROM acquisition_plan_revision")
	fun deleteAllRevisions()
}

/** One historical desired plan, with the actual registration optional for older receipts. */
data class LocationCapturePlanRow(
	@Embedded val desired: SourceDesiredPlanEntity,
	@ColumnInfo(name = "header_policy_revision") val headerPolicyRevision: Long?,
	@Embedded(prefix = "actual_") val actual: LocationRegistrationPlanEntity?,
)
