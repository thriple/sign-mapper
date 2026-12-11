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
    /**
     * True when (x, z) in the plane's own coordinates is inside its outline, and at least [margin]
     * metres from its edge (ARCore's outlines tend to run a little past the real edge).
     */
    fun contains(x: Float, z: Float, margin: Float = 0f): Boolean {
        var inside = false
        val n = outline.size / 2
        var j = n - 1
        for (i in 0 until n) {
            val xi = outline[i * 2]; val zi = outline[i * 2 + 1]
            val xj = outline[j * 2]; val zj = outline[j * 2 + 1]
            if ((zi > z) != (zj > z) && x < (xj - xi) * (z - zi) / (zj - zi) + xi) inside = !inside
            j = i
        }
        if (!inside || margin <= 0f) return inside
        j = n - 1
        for (i in 0 until n) {
            if (edgeDistance(x, z, outline[j * 2], outline[j * 2 + 1], outline[i * 2], outline[i * 2 + 1]) < margin) return false
            j = i
        }
        return true
    }

    private fun edgeDistance(x: Float, z: Float, ax: Float, az: Float, bx: Float, bz: Float): Float {
        val ex = bx - ax; val ez = bz - az
        val len2 = ex * ex + ez * ez
        val k = if (len2 > 0f) (((x - ax) * ex + (z - az) * ez) / len2).coerceIn(0f, 1f) else 0f
        val dx = x - (ax + ex * k); val dz = z - (az + ez * k)
        return kotlin.math.sqrt(dx * dx + dz * dz)
    }
}

object PlaneFill {
    /** Sine of the smallest angle between the view and a plane to fill it (about 25°). */
    const val MIN_ANGLE_SIN = 0.42f
    /** How far inside a plane's outline a point must land. */
    const val MARGIN = 0.05f

    /**
     * Distance along the ray from (o) in unit direction (d) to the nearest plane it hits inside the
     * plane's outline (at least [MARGIN] in from its edge), between [near] and [far] metres; -1 if
     * none. Planes seen nearly edge-on (less than [MIN_ANGLE_SIN], about 25°) are skipped: there a
     * small error in the plane throws the point far off, onto whatever is beyond it.
     */
    fun hit(o: FloatArray, d: FloatArray, planes: List<FlatPlane>, near: Float = 0.2f, far: Float = 5f): Float {
        var best = -1f
        for (p in planes) {
            val n = p.normal
            val den = d[0] * n[0] + d[1] * n[1] + d[2] * n[2]
            if (abs(den) < MIN_ANGLE_SIN) continue
            val t = ((p.center[0] - o[0]) * n[0] + (p.center[1] - o[1]) * n[1] + (p.center[2] - o[2]) * n[2]) / den
            if (t < near || t > far || (best >= 0f && t >= best)) continue
            val rx = o[0] + d[0] * t - p.center[0]; val ry = o[1] + d[1] * t - p.center[1]; val rz = o[2] + d[2] * t - p.center[2]
            val lx = rx * p.xAxis[0] + ry * p.xAxis[1] + rz * p.xAxis[2]
            val lz = rx * p.zAxis[0] + ry * p.zAxis[1] + rz * p.zAxis[2]
            if (p.contains(lx, lz, MARGIN)) best = t
        }
        return best
    }
}
