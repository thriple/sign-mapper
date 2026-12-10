package com.signmapper.app.geo

import kotlin.math.abs

/**
 * A flat surface ARCore found (floor, wall, ceiling): its centre, its axes in world space (y is the
 * normal) and its outline as (x, z) pairs in its own coordinates. ARCore stretches planes across
 * blank areas from their textured edges, so they cover surfaces with no points of their own.
 */
class FlatPlane(
    val center: FloatArray,
    val xAxis: FloatArray,
    val normal: FloatArray,
    val zAxis: FloatArray,
    val outline: FloatArray,
) {
    /** True when (x, z) in the plane's own coordinates is inside its outline. */
    fun contains(x: Float, z: Float): Boolean {
        var inside = false
        val n = outline.size / 2
        var j = n - 1
        for (i in 0 until n) {
            val xi = outline[i * 2]; val zi = outline[i * 2 + 1]
            val xj = outline[j * 2]; val zj = outline[j * 2 + 1]
            if ((zi > z) != (zj > z) && x < (xj - xi) * (z - zi) / (zj - zi) + xi) inside = !inside
            j = i
        }
        return inside
    }
}

object PlaneFill {
    /**
     * Distance along the ray from (o) in unit direction (d) to the nearest plane it hits inside the
     * plane's outline, between [near] and [far] metres; -1 if none.
     */
    fun hit(o: FloatArray, d: FloatArray, planes: List<FlatPlane>, near: Float = 0.2f, far: Float = 5f): Float {
        var best = -1f
        for (p in planes) {
            val n = p.normal
            val den = d[0] * n[0] + d[1] * n[1] + d[2] * n[2]
            if (abs(den) < 0.1f) continue // grazing: too unsure where it lands
            val t = ((p.center[0] - o[0]) * n[0] + (p.center[1] - o[1]) * n[1] + (p.center[2] - o[2]) * n[2]) / den
            if (t < near || t > far || (best >= 0f && t >= best)) continue
            val rx = o[0] + d[0] * t - p.center[0]; val ry = o[1] + d[1] * t - p.center[1]; val rz = o[2] + d[2] * t - p.center[2]
            val lx = rx * p.xAxis[0] + ry * p.xAxis[1] + rz * p.xAxis[2]
            val lz = rx * p.zAxis[0] + ry * p.zAxis[1] + rz * p.zAxis[2]
            if (p.contains(lx, lz)) best = t
        }
        return best
    }
}
