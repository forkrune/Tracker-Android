package com.adsamcik.tracker.shared.base.database.dao

import com.adsamcik.tracker.shared.base.database.data.LocationObservationDecision
import com.adsamcik.tracker.shared.base.database.data.SourceBrokerPurpose
import com.adsamcik.tracker.shared.base.database.data.SourceDestinationOwnerEntity

const val LOCATION_MAX_CONTINUOUS_INTERVAL_NANOS = 120_000_000_000L

// Used on capture commit and to recover older edges while their original evidence is still retained.
internal const val SAVE_LOCATION_CAPTURE_DUPLICATE_EDGES = """
	INSERT OR IGNORE INTO location_capture_duplicate_edge(
		sample_id, purpose, authority_id, previous_sample_id, last_duplicate_elapsed_nanos)
	SELECT newer.sample_id, capture.purpose, capture.authority_id, previous.sample_id,
		last_skipped.observed_elapsed_nanos
	FROM location_accepted_receipt newer
	JOIN location_sample_purpose_authority capture ON capture.sample_id = newer.sample_id
		AND capture.purpose = 'SESSION_CAPTURE' AND capture.authority_id = capture.service_run_id
	JOIN source_event_wal last_skipped ON last_skipped.source_kind = 1
		AND last_skipped.source_instance_id = newer.source_instance_id
		AND last_skipped.source_sequence = newer.source_sequence - 1
	JOIN location_observation_decision last_decision
		ON last_decision.observation_source_event_id = last_skipped.event_id
		AND last_decision.reason = '${LocationObservationDecision.CURATED_DUPLICATE_REASON}'
	JOIN location_accepted_receipt previous ON previous.sample_id = (
		SELECT candidate.sample_id FROM location_accepted_receipt candidate
		JOIN location_sample_purpose_authority earlier ON earlier.sample_id = candidate.sample_id
			AND earlier.purpose = capture.purpose AND earlier.authority_id = capture.authority_id
			AND earlier.service_run_id = capture.service_run_id
			AND earlier.logical_tracking_id = capture.logical_tracking_id
			AND earlier.session_segment_id = capture.session_segment_id
		WHERE candidate.source_instance_id = newer.source_instance_id
			AND candidate.registration_generation = newer.registration_generation
			AND candidate.source_sequence < newer.source_sequence
		ORDER BY candidate.source_sequence DESC LIMIT 1
	)
	WHERE typeof(newer.source_sequence) = 'integer' AND typeof(previous.source_sequence) = 'integer'
		AND newer.source_sequence - previous.source_sequence > 1
		AND previous.clock_domain_id = newer.clock_domain_id AND previous.boot_id = newer.boot_id
		AND previous.collected_data_epoch = newer.collected_data_epoch
		AND newer.observed_elapsed_realtime_nanos > previous.observed_elapsed_realtime_nanos
		AND newer.observed_elapsed_realtime_nanos - last_skipped.observed_elapsed_nanos
			BETWEEN 1 AND ${LOCATION_MAX_CONTINUOUS_INTERVAL_NANOS}
		AND newer.source_sequence - previous.source_sequence - 1 = (
			SELECT COUNT(*) FROM source_event_wal skipped
			JOIN location_observation_decision decision ON decision.observation_source_event_id = skipped.event_id
			LEFT JOIN source_event_wal prior ON prior.source_kind = skipped.source_kind
				AND prior.source_instance_id = skipped.source_instance_id
				AND prior.source_sequence = skipped.source_sequence - 1
				AND prior.source_sequence > previous.source_sequence
			WHERE skipped.source_kind = 1 AND skipped.source_instance_id = newer.source_instance_id
				AND skipped.registration_generation = newer.registration_generation
				AND typeof(skipped.source_sequence) = 'integer'
				AND skipped.source_sequence > previous.source_sequence AND skipped.source_sequence < newer.source_sequence
				AND skipped.logical_tracking_id = capture.logical_tracking_id AND skipped.service_run_id = capture.service_run_id
				AND skipped.clock_domain_id = newer.clock_domain_id
				AND skipped.captured_collected_data_epoch = newer.collected_data_epoch
				AND typeof(skipped.observed_elapsed_nanos) = 'integer'
				AND skipped.observed_elapsed_nanos > previous.observed_elapsed_realtime_nanos
				AND skipped.observed_elapsed_nanos < newer.observed_elapsed_realtime_nanos
				AND (prior.event_id IS NOT NULL OR skipped.source_sequence = previous.source_sequence + 1)
				AND skipped.observed_elapsed_nanos -
					COALESCE(prior.observed_elapsed_nanos, previous.observed_elapsed_realtime_nanos)
					BETWEEN 1 AND ${LOCATION_MAX_CONTINUOUS_INTERVAL_NANOS}
				AND skipped.authorization_purpose_eligibility_mask & ${SourceBrokerPurpose.MASK_SESSION_CAPTURE} != 0
				AND decision.decision = '${LocationObservationDecision.REJECTED}'
				AND decision.reason = '${LocationObservationDecision.CURATED_DUPLICATE_REASON}'
				AND decision.clock_domain_id = skipped.clock_domain_id
				AND decision.writer_projection_id = '${SourceDestinationOwnerEntity.LOCATION_CANONICAL_HANDOFF_PROJECTION_ID}'
		)
"""
