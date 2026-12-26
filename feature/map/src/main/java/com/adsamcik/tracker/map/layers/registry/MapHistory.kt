package com.adsamcik.tracker.map.layers.registry

import com.adsamcik.tracker.map.data.Bounds
import com.adsamcik.tracker.map.graphics.PolylineOptimizer
import com.adsamcik.tracker.map.layers.impl.farthestHistoryPoint
import com.adsamcik.tracker.map.presentation.udf.LatLngModel
import com.adsamcik.tracker.shared.base.database.dao.LocationFileContinuity
import com.adsamcik.tracker.shared.base.database.dao.MapPathRow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.TimeUnit
import kotlin.math.abs

private const val MAX_LONGITUDE_STEP = 180.0
private const val RESERVED_VERTICES = 3
private const val PAGE_SIZE = 2_000
private const val INTERIOR_BUDGET = 60_000
private const val WINDOW_GROWTH = 4L
private const val MAX_GAP_MS = 120_000L
private const val E7 = 10_000_000.0
private const val BLOCK_EDGES = 512
private const val INITIAL_TOLERANCE_METERS = 5.0

/**
 * Read through the entire inclusive interval. Estimate the next time window from the page
 * density to avoid sorting the entire remaining history for every LIMIT on the effective view.
 * Short pages exhaust only the current window. A full page resumes at the last (time, id).
 */
internal suspend fun readMapHistory(
    interval: LongRange,
    bounds: Bounds?,
    pageSize: Int = PAGE_SIZE,
    interiorBudget: Int = INTERIOR_BUDGET,
    fetch: suspend (fromMs: Long, toMs: Long, afterId: Long?, limit: Int) -> List<MapPathRow>,
): List<List<LatLngModel>> {
    require(pageSize > 0 && interiorBudget >= 2)
    val history = HistoryGeometry(bounds, interiorBudget)
    var from = interval.first
    var to = interval.last
    var afterId: Long? = null
    while (from <= interval.last) {
        currentCoroutineContext().ensureActive()
        val page = fetch(from, to, afterId, pageSize)
        for (row in page) history.append(row)
        val duration = if (page.size == pageSize) {
            val last = page.last()
            from = last.timeMs
            afterId = last.id
            last.timeMs - page.first().timeMs
        } else {
            if (to == interval.last) { break }
            val exhausted = to - from
            from = to + 1
            afterId = null
            exhausted
        }
        val span = duration.coerceIn(1L, Long.MAX_VALUE / WINDOW_GROWTH) * WINDOW_GROWTH
        to = if (from > Long.MAX_VALUE - span) { interval.last } else { minOf(interval.last, from + span) }
    }
    return history.finish()
}

/** Bound retained interior detail independently of the number of samples. Each section
 * additionally reserves its endpoints and a potential turn for closed excursions. */
private class HistoryGeometry(private val bounds: Bounds?, private val budget: Int) {
    private val sections = ArrayList<ArrayList<LatLngModel>>()
    private var previous: MapPathRow? = null
    private var interiors = 0
    private var tolerance = INITIAL_TOLERANCE_METERS
    private var compacted = false

    fun finish(): List<List<LatLngModel>> {
        // Apply the same level of detail to the final partial batch before dividing the draw budget.
        if (compacted) { compact() }
        return sections
    }

    fun append(row: MapPathRow) {
        val point = row.visiblePoint(bounds)
        val old = previous
        previous = if (point == null) { null } else { row }
        if (point == null) { return }
        if (old == null || !row.continues(old) || abs(sections.last().last().lng - point.lng) > MAX_LONGITUDE_STEP) {
            sections.add(ArrayList(2))
        }
        val section = sections.last()
        if (section.size >= RESERVED_VERTICES) { interiors++ }
        section.add(point)
        if (interiors >= budget) { compact() }
    }

    private fun compact() {
        compacted = true
        do {
            interiors = 0
            for (i in sections.indices) {
                val section = sections[i]
                if (section.size <= RESERVED_VERTICES) { continue }
                val reduced = reduceBlocks(section, tolerance)
                sections[i] = reduced
                interiors += (reduced.size - RESERVED_VERTICES).coerceAtLeast(0)
            }
            if (interiors > budget / 2) { tolerance *= 2.0 }
        } while (interiors > budget / 2)
    }
}

/** Overlap adjacent blocks by one real vertex and emit it once. Bounding the block
 * size limits the cost of an adversarial zigzag during intermediate simplification. */
private fun reduceBlocks(points: List<LatLngModel>, tolerance: Double): ArrayList<LatLngModel> {
    val result = ArrayList<LatLngModel>()
    result.add(points.first())
    var start = 0
    while (start < points.lastIndex) {
        val end = minOf(start + BLOCK_EDGES, points.lastIndex)
        val block = points.subList(start, end + 1)
        val kept = PolylineOptimizer.optimize(block, tolerance, maxPoints = block.size)
        for (i in 1 until kept.size) result.add(kept[i])
        start = end
    }
    if (result.size == 2 && result.first() == result.last()) {
        result.add(1, farthestHistoryPoint(points))
    }
    return result
}

private fun MapPathRow.visiblePoint(bounds: Bounds?): LatLngModel? {
    val lat = latE7?.div(E7) ?: return null
    val lng = lonE7?.div(E7) ?: return null
    if (lat !in -90.0..90.0 || lng !in -180.0..180.0) { return null }
    if (bounds != null && (lat !in bounds.south..bounds.north || !bounds.containsLongitude(lng))) { return null }
    return LatLngModel(lat, lng)
}

private fun MapPathRow.continues(old: MapPathRow): Boolean {
    val utcContinuous = timeMs > old.timeMs && timeMs - old.timeMs in 1..MAX_GAP_MS
    if (old.continuityId == null && continuityId == null) {
        return utcContinuous
    }
    if (!followsSequence(old)) {
        return false
    }
    return if (LocationFileContinuity.isImported(continuityId) || LocationFileContinuity.isImported(old.continuityId)) {
        utcContinuous
    } else {
        clockDomainId == old.clockDomainId && elapsedRealtimeNanos > old.elapsedRealtimeNanos &&
            elapsedRealtimeNanos - old.elapsedRealtimeNanos in 1..TimeUnit.MILLISECONDS.toNanos(MAX_GAP_MS)
    }
}

private fun MapPathRow.followsSequence(old: MapPathRow): Boolean {
    val sequence = old.continuitySequence ?: return false
    return sequence != Long.MAX_VALUE && continuitySequence == sequence + 1 &&
        LocationFileContinuity.samePath(old.continuityId, old.clockDomainId, continuityId, clockDomainId)
}
