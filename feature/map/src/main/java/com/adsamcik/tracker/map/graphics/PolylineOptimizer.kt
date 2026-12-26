package com.adsamcik.tracker.map.graphics

import com.adsamcik.tracker.map.presentation.udf.LatLngModel
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.cos

/**
 * Geometry utilities for reducing and regularizing polylines.
 * Implements Douglas-Peucker decimation followed by optional even spacing
 * + maxPoints enforcement.
 */
object PolylineOptimizer {

    /**
     * Simplify a polyline with Douglas-Peucker, then, if it is still over
     * [maxPoints], keep reducing it **shape-awarely** (by raising the
     * Douglas-Peucker tolerance) until it fits the budget.
     *
     * [evenSpacing] re-distributes the result into equal-distance samples. This
     * discards the shape-defining vertices Douglas-Peucker keeps (corners get
     * rounded off), so it defaults to `false` and should only be enabled when a
     * caller specifically wants uniform spacing (e.g. animation) rather than a
     * faithful route shape.
     *
     * [smoothingIterations] applies Chaikin corner-cutting *after* simplification,
     * rounding the shape-defining corners into a flowing curve so a GPS track reads
     * as smooth rather than a chain of straight segments. `0` (default) leaves the
     * geometry untouched. Each pass roughly doubles the point count, so the result
     * is clamped back to [maxPoints] by even-distance resampling of the already-
     * smooth curve (which stays smooth — there are no corners left to reintroduce).
     */
    fun optimize(
        points: List<LatLngModel>,
        toleranceMeters: Double,
        maxPoints: Int,
        evenSpacing: Boolean = false,
        smoothingIterations: Int = 0,
    ): List<LatLngModel> {
        if (points.size <= 2 || maxPoints < 2) return points
        if (points.size <= maxPoints && toleranceMeters <= 0.0 && smoothingIterations <= 0) return points

        val budget = if (smoothingIterations > 0) max(2, maxPoints / (1 shl smoothingIterations)) else maxPoints
        val simplified = if (toleranceMeters > 0.0 || points.size > budget) {
            val tolerance = if (toleranceMeters > 0.0) toleranceMeters else INITIAL_BUDGET_TOLERANCE_METERS
            simplifyToBudget(points, budget, tolerance)
        } else {
            points
        }

        if (smoothingIterations > 0) {
            var smoothed = chaikinSmooth(simplified, smoothingIterations)
            if (smoothed.size > maxPoints) smoothed = resampleEvenDistance(smoothed, maxPoints)
            return smoothed
        }

        if (!evenSpacing) return simplified
        return if (simplified.size <= 2) simplified else resampleEvenDistance(simplified, min(maxPoints, simplified.size))
    }

    /**
     * Chaikin corner-cutting: replaces every interior segment with two points at 1/4 and 3/4 of its
     * length, shaving the sharp corners a GPS track collects at turns into a smooth curve. The first
     * and last vertices are pinned, so the path stays anchored to the real recorded start and end
     * (and, for a live track, the tip stays exactly on the newest fix). Each pass ~doubles the count.
     */
    private fun chaikinSmooth(points: List<LatLngModel>, iterations: Int): List<LatLngModel> {
        if (points.size < 3 || iterations <= 0) return points
        var current = points
        repeat(iterations) {
            if (current.size < 3) return current
            val out = ArrayList<LatLngModel>(current.size * 2)
            out.add(current.first())
            for (i in 0 until current.size - 1) {
                val a = current[i]
                val b = current[i + 1]
                out.add(interpolate(a, b, CHAIKIN_NEAR))
                out.add(interpolate(a, b, CHAIKIN_FAR))
            }
            out.add(current.last())
            current = out
        }
        return current
    }

    /**
     * Run the geometric tolerance ladder in one Douglas-Peucker traversal. A split survives
     * only while its own distance exceeds the tolerance AND all its ancestors survive.
     * Each child inherits the tighter limit of its two endpoints (one is the parent split).
     * Once a level has too many vertices it can never fit, so stop exploring it.
     */
    private fun simplifyToBudget(
        points: List<LatLngModel>,
        maxPoints: Int,
        startTolerance: Double,
    ): List<LatLngModel> {
        if (maxPoints == 2) return listOf(points.first(), points.last())

        val budget = ToleranceBudget(startTolerance, maxPoints, points.size)
        val survivesThrough = ByteArray(points.size)
        survivesThrough[0] = budget.lastLevel.toByte()
        survivesThrough[points.lastIndex] = budget.lastLevel.toByte()

        // Visit the left child first. Its end becomes the start of the pending right child.
        val ends = IntArray(points.size)
        ends[0] = points.lastIndex
        var top = 0
        var start = 0
        while (top >= 0) {
            val end = ends[top]
            val ceiling = min(survivesThrough[start].toInt(), survivesThrough[end].toInt())
            if (ceiling < budget.level || end <= start + 1) {
                start = ends[top--]
                continue
            }

            val segment = ProjectedSegment(points[start], points[end])
            var maxDist = budget.tolerance
            var index = -1
            for (i in start + 1 until end) {
                val distance = segment.perpendicularDistanceMeters(points[i])
                if (distance > maxDist) {
                    maxDist = distance
                    index = i
                }
            }
            if (index == -1) {
                start = ends[top--]
            } else {
                survivesThrough[index] = budget.recordSplit(maxDist, ceiling)
                ends[++top] = index
            }
        }

        val out = ArrayList<LatLngModel>(budget.keepCount)
        for (i in points.indices) if (survivesThrough[i] >= budget.level) out.add(points[i])
        return if (out.size > maxPoints) downSampleEvenly(out, maxPoints) else out
    }

    /** Level zero means discarded. Level one is the caller's original tolerance. */
    private class ToleranceBudget(startTolerance: Double, private val maxPoints: Int, size: Int) {
        val lastLevel = if (size <= maxPoints) 1 else MAX_BUDGET_ITERATIONS + 1
        private val tolerances = DoubleArray(lastLevel + 1)
        private val expiresAt = IntArray(lastLevel + 1)
        var level = 1
            private set
        var keepCount = 2 // Endpoints are always retained.
            private set
        val tolerance: Double get() = tolerances[level]

        init {
            tolerances[1] = startTolerance
            for (i in 2..lastLevel) tolerances[i] = tolerances[i - 1] * BUDGET_TOLERANCE_GROWTH
        }

        fun recordSplit(distance: Double, ceiling: Int): Byte {
            var through = level
            while (through < ceiling && distance > tolerances[through + 1]) through++
            expiresAt[through]++
            keepCount++
            // Every counted split expires once, including splits pruned by an ancestor.
            while (keepCount > maxPoints && level < lastLevel) {
                keepCount -= expiresAt[level]
                level++
            }
            return through.toByte()
        }
    }

    private fun downSampleEvenly(points: List<LatLngModel>, maxPoints: Int): List<LatLngModel> {
        if (points.size <= maxPoints) return points
        val step = (points.size - 1).toDouble() / (maxPoints - 1)
        val out = ArrayList<LatLngModel>(maxPoints)
        var acc = 0.0
        while (out.size < maxPoints) {
            val idx = acc.toInt()
            out.add(points[idx])
            acc += step
        }
        if (out.last() != points.last()) out[out.lastIndex] = points.last()
        return out
    }

    private fun resampleEvenDistance(points: List<LatLngModel>, desired: Int): List<LatLngModel> {
        if (desired <= 2 || points.size <= 2) return points
        val distances = DoubleArray(points.size)
        var total = 0.0
        for (i in 1 until points.size) {
            total += distanceMeters(points[i - 1], points[i])
            distances[i] = total
        }
        if (total == 0.0) return points
        val step = total / (desired - 1)
        val out = ArrayList<LatLngModel>(desired)
        out.add(points.first())
        var target = step
        var j = 1
        while (out.size < desired - 1 && j < points.size) {
            val prevDist = distances[j - 1]
            val nextDist = distances[j]
            while (target <= nextDist && out.size < desired - 1) {
                val ratio = (target - prevDist) / (nextDist - prevDist).coerceAtLeast(1e-9)
                out.add(interpolate(points[j - 1], points[j], ratio))
                target += step
            }
            j++
        }
        out.add(points.last())
        return out
    }

    private fun distanceMeters(a: LatLngModel, b: LatLngModel): Double {
        val R = 6371000.0
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLon = Math.toRadians(b.lng - a.lng)
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val h = sin(dLat / 2) * sin(dLat / 2) + cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
        val c = 2 * kotlin.math.atan2(kotlin.math.sqrt(h), kotlin.math.sqrt(1 - h))
        return R * c
    }

    private fun interpolate(a: LatLngModel, b: LatLngModel, t: Double): LatLngModel = LatLngModel(
        lat = a.lat + (b.lat - a.lat) * t,
        lng = a.lng + (b.lng - a.lng) * t,
    )

    private class ProjectedSegment(
        private val a: LatLngModel,
        b: LatLngModel,
    ) {
        private val latRad = Math.toRadians((a.lat + b.lat) / 2.0)
        private val cosLat = cos(latRad)
        private val xB = Math.toRadians(b.lng - a.lng) * cosLat
        private val yB = Math.toRadians(b.lat - a.lat)
        private val lengthSquared = xB * xB + yB * yB

        fun perpendicularDistanceMeters(c: LatLngModel): Double {
            if (lengthSquared == 0.0) return distanceMeters(a, c)
            val xC = Math.toRadians(c.lng - a.lng) * cosLat
            val yC = Math.toRadians(c.lat - a.lat)
            val proj = ((xC * xB) + (yC * yB)) / lengthSquared
            val clamped = proj.coerceIn(0.0, 1.0)
            val xP = xB * clamped
            val yP = yB * clamped
            val dx = xC - xP
            val dy = yC - yP
            val earthR = 6371000.0
            return kotlin.math.sqrt(dx * dx + dy * dy) * earthR
        }
    }

    /** Starting tolerance for adaptive budget simplification when none is supplied. */
    private const val INITIAL_BUDGET_TOLERANCE_METERS = 1.0

    /** Geometric growth factor applied to the tolerance each budget iteration. */
    private const val BUDGET_TOLERANCE_GROWTH = 1.8

    /** Safety cap on adaptive iterations; growth makes this converge well before the limit. */
    private const val MAX_BUDGET_ITERATIONS = 40

    /** Chaikin corner-cutting ratios: the two cut points sit at 1/4 and 3/4 of each segment. */
    private const val CHAIKIN_NEAR = 0.25
    private const val CHAIKIN_FAR = 0.75
}
