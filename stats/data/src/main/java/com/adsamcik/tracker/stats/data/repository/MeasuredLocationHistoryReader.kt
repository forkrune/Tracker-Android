package com.adsamcik.tracker.stats.data.repository

import androidx.sqlite.db.SimpleSQLiteQuery
import com.adsamcik.tracker.shared.base.database.AppDatabase
import com.adsamcik.tracker.shared.base.database.dao.LocationReadScope
import com.adsamcik.tracker.shared.base.database.dao.LocationPathSampleRow
import com.adsamcik.tracker.shared.base.database.data.LocationAcceptedReceiptEntity
import com.adsamcik.tracker.shared.base.database.dao.MeasuredHistoryCandidate
import com.adsamcik.tracker.stats.api.repository.HistoryLocationCoverage
import com.adsamcik.tracker.stats.api.repository.HistoryLocationPoint
import com.adsamcik.tracker.stats.api.repository.HistoryMeasurement
import com.adsamcik.tracker.stats.api.repository.HistoryOrigin
import com.adsamcik.tracker.stats.api.repository.HistoryPosition
import com.adsamcik.tracker.stats.api.repository.HistoryProblem
import com.adsamcik.tracker.stats.api.repository.HistoryProblemReason
import com.adsamcik.tracker.stats.api.repository.HistoryPurpose
import com.adsamcik.tracker.stats.api.repository.HistoryRange
import com.adsamcik.tracker.stats.api.repository.HistorySource
import com.adsamcik.tracker.stats.api.repository.RadioLocationContextGap
import com.adsamcik.tracker.stats.api.repository.UnifiedHistoryRow
import kotlinx.coroutines.CancellationException
import javax.inject.Inject

/** Existing saved Location storage and retained qualifier, selected by actual point keys. */
internal class MeasuredLocationHistoryReader @Inject constructor(
    private val database: AppDatabase,
    private val qualified: RetainedLocationContextReader,
) {
    suspend fun candidates(range: HistoryRange, after: HistoryPosition?): List<MeasuredHistoryCandidate> {
        if (HistorySource.LOCATION !in range.sources) {
            return emptyList()
        }
        val origins = range.origins.intersect(LOCATION_ORIGINS)
        if (origins.isEmpty()) {
            return emptyList()
        }
        val capture = range.includesPurpose(HistoryPurpose.CAPTURE)
        val background = range.includesPurpose(HistoryPurpose.BACKGROUND)
        val unknown = range.includesPurpose(HistoryPurpose.UNKNOWN)
        val purpose = """CASE WHEN $capture AND EXISTS (SELECT 1 FROM location_sample_purpose_authority p
            WHERE p.sample_id = location_sample.id AND p.purpose = 'SESSION_CAPTURE') THEN 'CAPTURE'
            WHEN $background AND EXISTS (SELECT 1 FROM location_sample_purpose_authority p
            WHERE p.sample_id = location_sample.id AND p.purpose = 'AMBIENT_PRODUCT') THEN 'BACKGROUND'
            ELSE 'UNKNOWN' END"""
        val names = origins.joinToString(",") { "'${it.name}'" }
        val upper = if (after != null && after.startTimeMs < range.toExclusiveMs) {
            // Keep the entire tie group for the strict global seek. The comparison guards overflow.
            after.startTimeMs + 1L
        } else {
            range.toExclusiveMs
        }
        val seek = if (after == null) {
            ""
        } else {
            """AND (startTimeMs < ?3 OR (startTimeMs = ?3 AND
            (sortTag > ?4 OR (sortTag = ?4 AND identity > ?5))))"""
        }
        val bindings = mutableListOf<Any?>(range.fromInclusiveMs, upper)
        if (after != null) {
            bindings.addAll(listOf(after.startTimeMs, after.originTag, after.stableId))
        }
        val offset = if (origins == LOCATION_ORIGINS && unknown == 1) {
            DEFAULT_PROBE_OFFSET
        } else {
            FILTERED_PROBE_OFFSET
        }
        val sql = candidateSql(names, purpose, unknown, seek, offset)
        val query = SimpleSQLiteQuery(sql, bindings.toTypedArray())
        return database.trackingHistoryReadDao().measuredHistoryCandidates(query)
    }

    private fun HistoryRange.includesPurpose(purpose: HistoryPurpose): Int =
        if (purpose in purposes) { 1 } else { 0 }

    /**
     * Physical time indexes supply only a split point. Both disjoint ranges still use effective
     * measurements and all visibility checks. Equal timestamps stay together in the newer range.
     * If filtering leaves fewer than a page plus lookahead, the older range fills the shortfall.
     */
    private fun candidateSql(names: String, purpose: String, unknown: Int, seek: String, offset: Int): String {
        // Keep coordinate validation out of index selection. Its valid range spans the whole globe.
        fun window(from: String, to: String) = """SELECT * FROM (
            SELECT 'location' AS kind, ${LocationReadScope.HISTORY_ORIGIN} AS origin,
            $purpose AS purpose, 'location:' || printf('%020d', location_sample.id) AS identity,
            location_sample.time_ms AS startTimeMs, NULL AS endTimeMs, location_sample.id AS rowId,
            NULL AS writerId, NULL AS writerVersion, NULL AS factId, NULL AS factRevision,
            NULL AS itemIndex, lower(${LocationReadScope.HISTORY_ORIGIN}) || ':location' AS sortTag
            FROM effective_location_sample AS location_sample WHERE time_ms >= $from AND time_ms < $to
            AND CASE WHEN lat_e7 BETWEEN -900000000 AND 900000000
                AND lon_e7 BETWEEN -1800000000 AND 1800000000 THEN 1 ELSE 0 END
            AND ${LocationReadScope.HISTORY_RETAINED})
            WHERE origin IN ($names) AND (purpose != 'UNKNOWN' OR $unknown) $seek
            ORDER BY startTimeMs DESC, sortTag, identity LIMIT $CANDIDATE_LIMIT"""
        val recent = window("(SELECT cutoff FROM boundary)", "?2")
        val older = window("?1", """(SELECT CASE WHEN (SELECT COUNT(*) FROM recent) < $CANDIDATE_LIMIT
            THEN cutoff ELSE ?1 END FROM boundary)""")
        return """WITH boundary(cutoff) AS (
            SELECT COALESCE((SELECT time_ms FROM location_sample WHERE time_ms >= ?1 AND time_ms < ?2
                UNION ALL SELECT time_ms FROM location_point_correction WHERE time_ms >= ?1 AND time_ms < ?2
                ORDER BY time_ms DESC LIMIT 1 OFFSET $offset), ?1)),
            recent AS ($recent), older AS ($older)
            SELECT kind, origin, purpose, identity, startTimeMs, endTimeMs,
                rowId, writerId, writerVersion, factId, factRevision, itemIndex,
                NULL AS physicalEventId, NULL AS physicalIdentity
            FROM (SELECT * FROM recent UNION ALL SELECT * FROM older)
            ORDER BY startTimeMs DESC, sortTag, identity LIMIT $CANDIDATE_LIMIT"""
    }

    suspend fun qualify(candidates: List<MeasuredHistoryCandidate>, range: HistoryRange): MeasuredLocationHistoryRead {
        require(candidates.size <= MAX_MEASURED_CANDIDATES && candidates.all { it.kind == "location" })
        if (candidates.isEmpty()) {
            return MeasuredLocationHistoryRead(emptyMap(), emptySet())
        }
        val ids = candidates.map { requireNotNull(it.rowId) }
        require(ids.distinct().size == ids.size)
        val points = ids.chunked(64).flatMap { database.locationPurposeDao().savedFileSamples(it) }
            .associateBy { it.sample.id }
        val receipts = ids.chunked(64).flatMap { chunk ->
            database.locationPurposeDao().contextReceiptsForSamples(chunk, chunk.size + 1).also {
                require(it.size <= chunk.size) }
        }
        var readProblem: HistoryProblemReason? = null
        val proof = try { qualified.qualifySavedInTransaction(receipts) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: android.database.sqlite.SQLiteException) {
            readProblem = HistoryProblemReason.STORAGE_UNAVAILABLE
            RetainedLocationSavedSnapshot(emptyList())
        } catch (_: RuntimeException) {
            readProblem = HistoryProblemReason.INTEGRITY_UNAVAILABLE
            RetainedLocationSavedSnapshot(emptyList())
        }
        val imported = ids.chunked(64).flatMap { database.locationPurposeDao().importedHistorySampleIds(it) }.toSet()
        val names = MeasuredNativeSessionNames.load(database, proof.samples.mapNotNull { row ->
            (row.scope as? RadioContextScope.Session)?.owner?.logicalTrackingId
        })
        val problems = linkedSetOf<HistoryProblem>()
        (readProblem ?: proof.historyProblem)?.let { problems += HistoryProblem(HistorySource.LOCATION, it) }
        if (RadioLocationContextGap.LOCATION_DEPENDENCY_LIMIT in proof.gaps) {
            problems +=
            HistoryProblem(HistorySource.LOCATION, HistoryProblemReason.DEPENDENCY_OVERFLOW)
        }
        val rows = qualifyRows(candidates, range, points, receipts, proof, imported, names, problems)
        return MeasuredLocationHistoryRead(rows, problems)
    }

    // Keep the captured snapshot inputs and shared problem collector explicit without another mutable carrier.
    @Suppress("LongParameterList")
    private fun qualifyRows(
        candidates: List<MeasuredHistoryCandidate>,
        range: HistoryRange,
        points: Map<Long, LocationPathSampleRow>,
        receipts: List<LocationAcceptedReceiptEntity>,
        proof: RetainedLocationSavedSnapshot,
        imported: Set<Long>,
        names: MeasuredNativeSessionNames,
        problems: MutableSet<HistoryProblem>,
    ): Map<HistoryPosition, UnifiedHistoryRow> {
        val byId = proof.samples.groupBy { it.sample.id }
        return candidates.mapNotNull { candidate ->
            val path = points[candidate.rowId] ?: return@mapNotNull null
            val sample = path.sample
            if (sample.timeMs != candidate.startTimeMs ||
                sample.timeMs !in range.fromInclusiveMs until range.toExclusiveMs) {
                problems += HistoryProblem(HistorySource.LOCATION, HistoryProblemReason.INTEGRITY_UNAVAILABLE)
                return@mapNotNull null
            }
            if (sample.id in proof.erasedNativeSampleIds && sample.id !in imported) {
                return@mapNotNull null
            }
            val available = byId[sample.id].orEmpty()
            val purpose = locationPurpose(range, available, sample.id, receipts, imported, proof)
                ?: return@mapNotNull null
            locationRow(candidate, path, purpose, available, names)
        }.toMap()
    }

    private fun locationPurpose(
        range: HistoryRange,
        available: List<QualifiedRetainedLocationSample>,
        sampleId: Long,
        receipts: List<LocationAcceptedReceiptEntity>,
        imported: Set<Long>,
        proof: RetainedLocationSavedSnapshot,
    ): HistoryPurpose? = when {
        HistoryPurpose.CAPTURE in range.purposes && available.any { it.scope is RadioContextScope.Session } ->
            HistoryPurpose.CAPTURE
        HistoryPurpose.BACKGROUND in range.purposes && available.any { it.scope is RadioContextScope.Ambient } ->
            HistoryPurpose.BACKGROUND
        HistoryPurpose.UNKNOWN in range.purposes && available.isEmpty() &&
            canShowUnknownPurpose(sampleId, receipts, imported, proof) -> HistoryPurpose.UNKNOWN
        else -> null
    }

    private fun canShowUnknownPurpose(
        sampleId: Long,
        receipts: List<LocationAcceptedReceiptEntity>,
        imported: Set<Long>,
        proof: RetainedLocationSavedSnapshot,
    ): Boolean = sampleId in imported || receipts.none { it.sampleId == sampleId } ||
        proof.erasedNativeScopeSampleIds?.let { sampleId !in it } == true

    private fun locationRow(
        candidate: MeasuredHistoryCandidate,
        path: LocationPathSampleRow,
        purpose: HistoryPurpose,
        available: List<QualifiedRetainedLocationSample>,
        names: MeasuredNativeSessionNames,
    ): Pair<HistoryPosition, UnifiedHistoryRow> {
        val sample = path.sample
        val grants = available.filter {
            when (purpose) {
                HistoryPurpose.CAPTURE -> it.scope is RadioContextScope.Session
                HistoryPurpose.BACKGROUND -> it.scope is RadioContextScope.Ambient
                else -> false
            }
        }
        val name = grants.mapNotNull { (it.scope as? RadioContextScope.Session)?.owner?.logicalTrackingId }
            .mapNotNull { names.point(it, sample.timeMs) }.distinct().joinToString(", ").takeIf(String::isNotBlank)
        val point = HistoryLocationPoint(sample.timeMs, requireNotNull(sample.latE7), requireNotNull(sample.lonE7),
            sample.hAccM?.takeIf { it.isFinite() && it >= 0f }, path.continuityId, sample.id)
        val position = measuredHistoryPosition(candidate)
        return position to UnifiedHistoryRow(position, null, setOf(HistoryOrigin.valueOf(candidate.origin)), purpose,
            name = name, sections = emptyList(), measurement = HistoryMeasurement.Location(point,
                if (grants.isNotEmpty()) {
                    HistoryLocationCoverage.QUALIFIED
                } else {
                    HistoryLocationCoverage.LEGACY_UNVERIFIABLE
                }))
    }
}

internal data class MeasuredLocationHistoryRead(val rows: Map<HistoryPosition, UnifiedHistoryRow>,
    val problems: Set<HistoryProblem>)

private const val MAX_MEASURED_CANDIDATES = 100
private const val CANDIDATE_LIMIT = MAX_MEASURED_CANDIDATES + 1
private val LOCATION_ORIGINS = setOf(HistoryOrigin.LOCAL, HistoryOrigin.IMPORTED, HistoryOrigin.LEGACY)
// Fixed lookahead into covering indexes, independent of page depth. Filters can reject most keys.
private const val DEFAULT_PROBE_OFFSET = 2 * CANDIDATE_LIMIT - 1
private const val FILTERED_PROBE_OFFSET = 16 * CANDIDATE_LIMIT - 1
