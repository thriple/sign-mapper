package com.signmapper.app.geo

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/** How far to turn the top-down plan so the main walls run straight across and down. */
object PlanAngle {
    /**
     * The same turn the viewer picks for [points] (x, y, z triples): up to 60k of them, leaving out
     * floor and ceiling (15 cm in from the 5th and 95th height percentiles) when the room is over 60 cm tall.
     */
    fun of(points: FloatArray): Float {
        val n = points.size / 3
        if (n == 0) return 0f
        val ys = FloatArray(n) { points[it * 3 + 1] }.also { it.sort() }
        val floorY = ys[((n - 1) * 0.05f).toInt()]
        val ceilY = ys[((n - 1) * 0.95f).toInt()]
        val lo = if (ceilY - floorY > 0.6f) floorY + 0.15f else Float.NEGATIVE_INFINITY
        val hi = if (ceilY - floorY > 0.6f) ceilY - 0.15f else Float.POSITIVE_INFINITY
        val stride = max(1, n / 60_000)
        val m = (n + stride - 1) / stride
        val sample = FloatArray(m * 3)
        for (j in 0 until m) System.arraycopy(points, j * stride * 3, sample, j * 3, 3)
        return wallAngle(sample, m, lo, hi)
    }

    /**
     * The turn (-44 to 45 degrees) that lines the walls up with the screen: walls are long straight runs
     * of points, so when they line up, the counts per column and per row bunch into a few sharp peaks.
     */
    fun wallAngle(sample: FloatArray, n: Int, lo: Float, hi: Float): Float {
        val xs = FloatArray(n); val zs = FloatArray(n)
        var m = 0
        for (j in 0 until n) {
            val y = sample[j * 3 + 1]
            if (y < lo || y > hi) continue
            xs[m] = sample[j * 3]; zs[m] = sample[j * 3 + 2]; m++
        }
        if (m < 50) return 0f
        var mx = 0f; var mz = 0f
        for (j in 0 until m) { mx += xs[j]; mz += zs[j] }
        mx /= m; mz /= m
        var rad = 0f
        for (j in 0 until m) rad = max(rad, hypot(xs[j] - mx, zs[j] - mz))
        val bins = 2000
        val bin = max(0.05f, 2f * rad / (bins - 1))
        val hx = IntArray(bins); val hz = IntArray(bins)
        var best = 0
        var bestScore = -1L
        for (deg in 0 until 90) {
            val a = Math.toRadians(deg.toDouble())
            val c = cos(a).toFloat(); val sn = sin(a).toFloat()
            hx.fill(0); hz.fill(0)
            for (j in 0 until m) {
                val dx = xs[j] - mx; val dz = zs[j] - mz
                hx[((c * dx - sn * dz + rad) / bin).toInt().coerceIn(0, bins - 1)]++
                hz[((sn * dx + c * dz + rad) / bin).toInt().coerceIn(0, bins - 1)]++
            }
            var score = 0L
            for (b in 0 until bins) score += hx[b].toLong() * hx[b] + hz[b].toLong() * hz[b]
            if (score > bestScore) { bestScore = score; best = deg }
        }
        return (if (best > 45) best - 90 else best).toFloat() // the smallest turn that lines the walls up
    }
}
