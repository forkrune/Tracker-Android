package com.adsamcik.tracker.map.layers.registry

import com.adsamcik.tracker.map.data.Bounds
import com.adsamcik.tracker.map.data.GeoJsonConverter
import com.adsamcik.tracker.map.layers.impl.simplifyHistorySegments
import com.adsamcik.tracker.map.presentation.udf.LatLngModel
import com.adsamcik.tracker.shared.base.database.dao.MapPathRow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MapHistoryTest {
    private fun fix(id: Long, time: Long = id * 1_000) = MapPathRow(
        id, time, id.toInt(), 0, null, 0, null, null,
    )

    private suspend fun render(
        rows: List<MapPathRow>,
        interval: LongRange = 0L..Long.MAX_VALUE,
        bounds: Bounds? = null,
    ): List<List<LatLngModel>> = readMapHistory(interval, bounds, pageSize = 2, interiorBudget = 8) {
        from, to, after, limit ->
        rows.filter { it.timeMs in from..to && (after == null || it.timeMs > from || it.id > after) }.take(limit)
    }

    @Test
    fun `all journeys survive compaction including the middle and the range endpoints`() = runTest {
        var next = 1L
        var reads = 0
        val path = readMapHistory(1_000L..240_000_000L, null) { from, to, after, limit ->
            assertTrue(limit <= 2_000)
            val first = maxOf((from + 999) / 1_000, (after ?: 0) + 1)
            assertEquals(next, first)
            val size = minOf(limit.toLong(), to / 1_000 - first + 1).toInt()
            reads += size
            List(size) {
                val id = next++
                fix(id).copy(
                    continuityId = "path-${(id - 1) / 10_000}",
                    continuitySequence = id,
                    clockDomainId = "clock",
                    elapsedRealtimeNanos = id * 1_000_000_000,
                )
            }
        }
        assertEquals(240_000, reads)
        assertEquals(24, path.size)
        assertTrue(path.sumOf { it.size } <= 60_000 + 3 * path.size)
        val rendered = simplifyHistorySegments(path, maxPoints = 6_000)
        val json = GeoJsonConverter.segmentsToFeatureCollection(rendered)
        assertEquals(24, Regex("LineString").findAll(json).count())
        rendered.forEachIndexed { index, section ->
            assertEquals((index * 10_000 + 1) / 1e7, section.first().lat)
            assertEquals((index + 1) * 10_000 / 1e7, section.last().lat)
            assertTrue(section.zipWithNext().all { (a, b) -> a.lat < b.lat })
        }
    }

    @Test
    fun `time ties across pages and sparse windows respect inclusive date bounds`() = runTest {
        val rows = listOf(fix(1, 9), fix(2, 10), fix(3, 10), fix(4, 10), fix(5, 99_999_999), fix(6, 100_000_000))
        val path = render(rows, 10L..99_999_999L)
        assertEquals(listOf(2, 3, 4, 5), path.map { (it.single().lat * 1e7).toInt() })
        assertTrue(render(rows, 100L..200L).isEmpty())
        assertEquals(1, render(listOf(fix(1, Long.MAX_VALUE))).size)
        val last = listOf(fix(1, Long.MAX_VALUE - 1), fix(2, Long.MAX_VALUE), fix(3, Long.MAX_VALUE))
        assertEquals(3, render(last).flatten().size)
    }

    @Test
    fun `regular and wrapped viewport excursions and missing fixes break legacy lines`() = runTest {
        val rows = listOf(fix(1), fix(2), fix(3).copy(lonE7 = 50_000_000), fix(4), fix(5).copy(latE7 = null), fix(6))
        val normal = render(rows, bounds = Bounds(1.0, 1.0, -1.0, -1.0))
        assertEquals(listOf(2, 1, 1), normal.map { it.size })
        val wrapped = rows.map { if (it.lonE7 == 0) it.copy(lonE7 = -1_790_000_000) else it }
        val result = render(wrapped, bounds = Bounds(1.0, -170.0, -1.0, 170.0))
        assertEquals(listOf(2, 1, 1), result.map { it.size })
    }

    @Test
    fun `a legacy gap and a dateline crossing never generate a chord across the map`() = runTest {
        val rows = listOf(
            fix(1).copy(lonE7 = 1_790_000_000),
            fix(2).copy(lonE7 = -1_790_000_000),
            fix(3, 123_000).copy(lonE7 = -1_780_000_000),
        )
        assertEquals(listOf(1, 1, 1), render(rows).map { it.size })
    }

    @Test
    fun `native clock and sequence breaks and imported time gaps survive page boundaries`() = runTest {
        val native = (1L..5L).map { id ->
            fix(id).copy(
                continuityId = "native", continuitySequence = if (id > 2) id + 1 else id,
                clockDomainId = if (id > 4) "b" else "a", elapsedRealtimeNanos = id * 1_000_000_000,
            )
        }
        val imported = listOf(6L, 7L, 8L).map { id ->
            fix(id, if (id == 8L) 500_000 else id * 1_000).copy(
                continuityId = "imported-location:fixture", continuitySequence = id,
            )
        }
        assertEquals(listOf(2, 2, 1, 2, 1), render(native + imported).map { it.size })
    }

    @Test
    fun `short closed excursion is still visible after exhausting the interior budget`() = runTest {
        val rows = List(30) { i -> fix(i + 1L).copy(latE7 = if (i == 5) { 30 } else { 0 }) }
        val history = render(rows)
        assertEquals(3, history.single().size)
        val path = simplifyHistorySegments(history, maxPoints = 2).single()
        assertEquals(listOf(0.0, 0.000003, 0.0), path.map { it.lat })
    }

    @Test
    fun `dense rendering keeps recorded corners closed trips and stationary markers`() {
        val a = LatLngModel(0.0, 0.0)
        val b = LatLngModel(0.01, 0.0)
        val c = LatLngModel(0.01, 0.01)
        val sections = listOf(listOf(a, b, c), listOf(a, b, a), listOf(c, c))
        val drawn = simplifyHistorySegments(sections, maxPoints = 9)
        assertEquals(listOf(a, b, c), drawn[0])
        assertEquals(listOf(a, b, a), drawn[1])
        assertEquals(listOf(c), drawn[2])
        assertEquals(listOf(a, b, a), simplifyHistorySegments(listOf(sections[1]), 2).single())
        assertTrue(simplifyHistorySegments(listOf(sections[0]), 12).single().size > 3)
    }
}
