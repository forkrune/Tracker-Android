package com.adsamcik.tracker.map.graphics

import com.adsamcik.tracker.map.presentation.udf.LatLngModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Random

class PolylineBudgetTest {
    @Test
    fun `a child cannot survive a discarded split even when its own error is larger`() {
        val points = listOf(-6, 0, -5, 8, -8, 7, -6, 1, -8, -5, -3, 1).mapIndexed { i, height ->
            LatLngModel(height * 0.00001, i * 0.00001)
        }
        // Increasing tolerance from 1 to 1.8 to 3.24 metres removes the parents of 1 and 7.
        val expected = listOf(0, 3, 4, 5, 8, 11).map(points::get)
        assertEquals(expected, PolylineOptimizer.optimize(points, 1.0, 6))
        assertEquals(
            PolylineOptimizer.optimize(expected, 0.0, 24, smoothingIterations = 2),
            PolylineOptimizer.optimize(points, 1.0, 24, smoothingIterations = 2),
        )
    }

    @Test
    fun `applying a budget visits no more points than one uncapped traversal`() {
        val random = Random(601)
        val raw = List(12_000) { i -> LatLngModel(random.nextInt(300) * 0.000001, i * 0.00001) }
        var reads = 0
        val counted = object : AbstractList<LatLngModel>() {
            override val size = raw.size
            override fun get(index: Int): LatLngModel {
                reads++
                return raw[index]
            }
        }

        val uncapped = PolylineOptimizer.optimize(counted, 5.0, raw.size)
        val singlePassReads = reads
        reads = 0
        val capped = PolylineOptimizer.optimize(counted, 5.0, 625)
        assertTrue(uncapped.size > 625)
        assertTrue(reads <= singlePassReads, "Budget required $reads reads, uncapped used $singlePassReads")
        assertEquals(296, capped.size)
        assertEquals(raw.first(), capped.first())
        assertEquals(raw.last(), capped.last())
    }

    @Test
    fun `tiny tolerance still uses recorded vertices when growth is exhausted`() {
        val points = List(21) { i -> LatLngModel((i % 2) * 0.001, i * 0.001) }
        val expected = listOf(0, 5, 10, 15, 20).map(points::get)
        assertEquals(expected, PolylineOptimizer.optimize(points, 1e-14, 5))
        assertEquals(
            listOf(points.first(), points.last()),
            PolylineOptimizer.optimize(points, 0.0, 2, smoothingIterations = 2),
        )
    }
}
