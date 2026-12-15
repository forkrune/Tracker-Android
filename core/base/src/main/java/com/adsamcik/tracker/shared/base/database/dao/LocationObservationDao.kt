package com.adsamcik.tracker.shared.base.database.dao

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Query
import com.adsamcik.tracker.shared.base.database.data.LocationObservation
import com.adsamcik.tracker.shared.base.database.data.LocationObservationDecision
import com.adsamcik.tracker.shared.base.database.data.LocationSample
import com.adsamcik.tracker.shared.base.database.data.SourceProjectionJoinStateEntity

data class LocationObservationRef(
	val id: Long,
	val fixTimeMs: Long,
)

/** A stored observation with its optional decision, expected sample and keyed curation state. */
data class LocationCanonicalOutcome(
	@Embedded val observation: LocationObservation,
	@Embedded(prefix = "decision_") val decision: LocationObservationDecision?,
	@Embedded(prefix = "sample_") val sample: LocationSample?,
	@Embedded(prefix = "state_") val state: SourceProjectionJoinStateEntity?,
)

@Dao
interface LocationObservationDao : BaseDao<LocationObservation> {
	@Query("SELECT MIN(fix_time_ms) FROM location_observation")
	suspend fun minFixTimeMs(): Long?
	@Query("SELECT COUNT(*) FROM location_observation")
	suspend fun countAll(): Long

	/**
	 * Reads `location_observation` rows. Query conditions include `id > :afterId`. Orders by `id`.
	 * Returns at most `limit` rows.
	 */
	@Query("SELECT * FROM location_observation WHERE id > :afterId ORDER BY id LIMIT :limit")
	suspend fun retentionPage(afterId: Long, limit: Int): List<LocationObservation>

	@Query("SELECT EXISTS(SELECT 1 FROM location_observation WHERE source_event_id = :sourceEventId)")
	suspend fun existsBySourceEventId(sourceEventId: String): Boolean

	/**
	 * Reads `location_observation` rows. Query conditions include `source_event_id = :sourceEventId`.
	 * Returns at most 1 row. Returns null when no row matches.
	 */
	@Query(
		"""
		SELECT * FROM location_observation
		WHERE source_event_id = :sourceEventId
		LIMIT 1
		""",
	)
	suspend fun getBySourceEventId(sourceEventId: String): LocationObservation?

	/** One row per event. Use the expected product signal even when the stored decision link is corrupt. */
	@Query(
		"""
		SELECT observation.*,
			decision.id AS decision_id,
			decision.observation_source_event_id AS decision_observation_source_event_id,
			decision.decision AS decision_decision,
			decision.reason AS decision_reason,
			decision.decision_version AS decision_decision_version,
			decision.writer_projection_id AS decision_writer_projection_id,
			decision.writer_projection_version AS decision_writer_projection_version,
			decision.writer_binding_generation AS decision_writer_binding_generation,
			decision.writer_owner_generation AS decision_writer_owner_generation,
			decision.accepted_sample_source_signal_id AS decision_accepted_sample_source_signal_id,
			decision.source_signal_id AS decision_source_signal_id,
			decision.clock_domain_id AS decision_clock_domain_id,
			decision.decided_at_ms AS decision_decided_at_ms,
			decision.source_revision AS decision_source_revision,
			sample.id AS sample_id,
			sample.time_ms AS sample_time_ms,
			sample.elapsed_realtime_nanos AS sample_elapsed_realtime_nanos,
			sample.lat_e7 AS sample_lat_e7,
			sample.lon_e7 AS sample_lon_e7,
			sample.alt_m AS sample_alt_m,
			sample.raw_gps_alt_m AS sample_raw_gps_alt_m,
			sample.h_acc_m AS sample_h_acc_m,
			sample.v_acc_m AS sample_v_acc_m,
			sample.speed_mps AS sample_speed_mps,
			sample.speed_accuracy_mps AS sample_speed_accuracy_mps,
			sample.provider AS sample_provider,
			sample.quality AS sample_quality,
			sample.motion_state AS sample_motion_state,
			sample.policy AS sample_policy,
			sample.bucket_id AS sample_bucket_id,
			sample.created_at AS sample_created_at,
			sample.received_elapsed_realtime_nanos AS sample_received_elapsed_realtime_nanos,
			sample.delivery_age_ms AS sample_delivery_age_ms,
			sample.acquisition_mode AS sample_acquisition_mode,
			sample.request_priority AS sample_request_priority,
			sample.permission_precision AS sample_permission_precision,
			sample.batch_index AS sample_batch_index,
			sample.batch_size AS sample_batch_size,
			sample.is_mock AS sample_is_mock,
			sample.estimator_version AS sample_estimator_version,
			sample.calibration_version AS sample_calibration_version,
			sample.source_signal_id AS sample_source_signal_id,
			sample.source_event_id AS sample_source_event_id,
			sample.clock_domain_id AS sample_clock_domain_id,
			sample.source_revision AS sample_source_revision,
			sample.alt_datum AS sample_alt_datum,
			sample.alt_source AS sample_alt_source,
			sample.alt_conversion_status AS sample_alt_conversion_status,
			sample.raw_gps_alt_datum AS sample_raw_gps_alt_datum,
			sample.alt_model_version AS sample_alt_model_version,
			sample.raw_platform_speed_mps AS sample_raw_platform_speed_mps,
			sample.raw_platform_speed_accuracy_mps AS sample_raw_platform_speed_accuracy_mps,
			sample.bearing_deg AS sample_bearing_deg,
			sample.bearing_accuracy_deg AS sample_bearing_accuracy_deg,
			sample.boot_clock_domain_id AS sample_boot_clock_domain_id,
			sample.legacy_lat AS sample_legacy_lat,
			sample.legacy_lon AS sample_legacy_lon,
			sample.legacy_alt_m AS sample_legacy_alt_m,
			state.projection_id AS state_projection_id,
			state.projection_version AS state_projection_version,
			state.state_key AS state_state_key,
			state.logical_tracking_id AS state_logical_tracking_id,
			state.minimum_required_ordinal AS state_minimum_required_ordinal,
			state.payload_version AS state_payload_version,
			state.payload AS state_payload,
			state.updated_at_ms AS state_updated_at_ms
		FROM location_observation AS observation
		LEFT JOIN location_observation_decision AS decision
			ON decision.observation_source_event_id = observation.source_event_id
		LEFT JOIN location_sample AS sample
			ON sample.source_signal_id = :canonicalSignalId
			AND decision.decision IN ('ACCEPTED', 'REJECTED')
		LEFT JOIN source_projection_join_state AS state
			ON state.projection_id = :projectionId
			AND state.projection_version = :projectionVersion
			AND state.state_key = :stateKey
			AND decision.decision IN ('ACCEPTED', 'REJECTED')
		WHERE observation.source_event_id = :sourceEventId
		""",
	)
	suspend fun readCanonicalOutcome(
		sourceEventId: String,
		canonicalSignalId: String,
		projectionId: String,
		projectionVersion: Int,
		stateKey: String,
	): LocationCanonicalOutcome?

	/** Check for partial terminal output when a verified raw observation has no decision. */
	@Query(
		"""
		SELECT EXISTS(
			SELECT 1 FROM location_sample
			WHERE source_signal_id = :canonicalSignalId OR source_event_id = :sourceEventId
		) OR EXISTS(
			SELECT 1 FROM location_observation_decision WHERE source_signal_id = :canonicalSignalId
		) OR EXISTS(
			SELECT 1 FROM location_accepted_receipt WHERE source_event_id = :sourceEventId
		) OR EXISTS(
			SELECT 1 FROM source_projection_join_state
			WHERE projection_id = :projectionId AND projection_version = :projectionVersion AND state_key = :stateKey
		)
		""",
	)
	suspend fun hasCanonicalTerminalEvidence(
		sourceEventId: String,
		canonicalSignalId: String,
		projectionId: String,
		projectionVersion: Int,
		stateKey: String,
	): Boolean

	@Query(
		"""
		SELECT * FROM location_observation
		WHERE fix_time_ms >= :fromMs AND fix_time_ms < :toMs
		ORDER BY fix_time_ms ASC, id ASC
		""",
	)
	suspend fun getBetween(fromMs: Long, toMs: Long): List<LocationObservation>

	@Query(
		"""
		SELECT * FROM location_observation
		WHERE clock_domain_id = :clockDomainId
		  AND fix_elapsed_realtime_nanos >= :fromElapsedRealtimeNanos
		  AND fix_elapsed_realtime_nanos <= :toElapsedRealtimeNanos
		ORDER BY fix_elapsed_realtime_nanos ASC, batch_index ASC, id ASC
		""",
	)
	suspend fun getInClockDomain(
		clockDomainId: String,
		fromElapsedRealtimeNanos: Long,
		toElapsedRealtimeNanos: Long,
	): List<LocationObservation>

	/**
	 * Provider fixes explicitly accepted by the curated pipeline.
	 *
	 * This deliberately joins the immutable provider-fix identity to an append-only decision. A
	 * same-valued timestamp/coordinate match is not evidence of acceptance: a batched callback can
	 * contain distinct fixes with identical values, and a later filter can reject only one of them.
	 */
	@Query(
		"""
		SELECT observation.*
		FROM location_observation AS observation
		INNER JOIN location_observation_decision AS decision
			ON decision.observation_source_event_id = observation.source_event_id
			AND decision.decision = 'ACCEPTED'
		WHERE observation.fix_time_ms >= :fromMs
		  AND observation.fix_time_ms < :toMs
		ORDER BY observation.fix_time_ms ASC, observation.id ASC
		""",
	)
	suspend fun getObservedPresenceSupportBetween(fromMs: Long, toMs: Long): List<LocationObservation>

	@Query("SELECT COALESCE(MAX(id), 0) FROM location_observation")
	suspend fun maxId(): Long

	/** Stable, bounded snapshot page for diagnostic/research exports. */
	@Query(
		"""
		SELECT * FROM location_observation
		WHERE id > :afterId AND id <= :throughId
		  AND fix_time_ms >= :fromMs AND fix_time_ms <= :toMsInclusive
		ORDER BY id ASC
		LIMIT :limit
		""",
	)
	suspend fun getExportChunk(
		fromMs: Long,
		toMsInclusive: Long,
		afterId: Long,
		throughId: Long,
		limit: Int,
	): List<LocationObservation>

	/**
	 * Observations that arrived after a checkpoint snapshot but belong behind its compacted horizon.
	 * [throughId] makes the scan a stable snapshot: later inserts remain above the next watermark.
	 */
	@Query(
		"""
		SELECT id, fix_time_ms AS fixTimeMs
		FROM location_observation
		WHERE id > :afterId AND id <= :throughId AND fix_time_ms < :beforeFixTimeMs
		ORDER BY id ASC
		""",
	)
	suspend fun getLateArrivals(
		afterId: Long,
		throughId: Long,
		beforeFixTimeMs: Long,
	): List<LocationObservationRef>

	@Query("DELETE FROM location_observation WHERE fix_time_ms < :beforeMs")
	suspend fun deleteOlderThan(beforeMs: Long): Int

	/**
	 * Deletes `location_observation` rows matching the supplied scope. Query conditions include
	 * `source_event_id IN (:sourceEventIds)`. Returns the affected row count.
	 */
	@Query("DELETE FROM location_observation WHERE source_event_id IN (:sourceEventIds)")
	suspend fun deleteBySourceEventIds(sourceEventIds: List<String>): Int

	/**
	 * Deletes `location_observation` rows matching the supplied scope. Query conditions include `id
	 * IN (:ids)`. Returns the affected row count.
	 */
	@Query("DELETE FROM location_observation WHERE id IN (:ids)")
	suspend fun deleteExactIds(ids: List<Long>): Int

	/** Deletes only evidence covered by both the temporal checkpoint and its observation watermark. */
	@Query("DELETE FROM location_observation WHERE fix_time_ms < :beforeMs AND id <= :throughId")
	suspend fun deleteOlderThanThroughId(beforeMs: Long, throughId: Long): Int

	@Query("DELETE FROM location_observation")
	fun deleteAll()
}
