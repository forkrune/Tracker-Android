package com.adsamcik.tracker.shared.base.database.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

/** A saved trip edge across fixes rejected solely as duplicates. */
@Entity(
	tableName = "location_capture_duplicate_edge",
	primaryKeys = ["sample_id", "purpose", "authority_id"],
	foreignKeys = [
		ForeignKey(
			entity = LocationSamplePurposeAuthorityEntity::class,
			parentColumns = ["sample_id", "purpose", "authority_id"],
			childColumns = ["sample_id", "purpose", "authority_id"], onDelete = ForeignKey.CASCADE,
		),
		ForeignKey(
			entity = LocationSamplePurposeAuthorityEntity::class,
			parentColumns = ["sample_id", "purpose", "authority_id"],
			childColumns = ["previous_sample_id", "purpose", "authority_id"], onDelete = ForeignKey.CASCADE,
		),
	],
	indices = [Index(value = ["previous_sample_id", "purpose", "authority_id"],
		name = "idx_location_capture_duplicate_previous")],
)
internal data class LocationCaptureDuplicateEdge(
	@ColumnInfo(name = "sample_id") val sampleId: Long,
	val purpose: String,
	@ColumnInfo(name = "authority_id") val authorityId: String,
	@ColumnInfo(name = "previous_sample_id") val previousSampleId: Long,
	@ColumnInfo(name = "last_duplicate_elapsed_nanos") val lastDuplicateElapsedNanos: Long,
)
