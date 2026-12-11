package com.signmapper.app.splat

import com.signmapper.app.export.KeyframeInfo
import com.signmapper.app.export.Transforms
import kotlin.math.max

/**
 * Haze scores for trained splats: how strongly each one sits in space the camera saw through.
 *
 * Each keyframe gets a coarse depth map from the scan's measured points (quarter resolution, then
 * the nearest surface within 5 cells, about 20 px, so gaps in a sparse cloud don't let farther
 * points show through). A splat is "seen through" in a frame when it is clearly in front of that
 * frame's surface (by max(15 cm, 8%)) and "on" the surface when within that margin. Its score is
 * the number of frames that saw through it, or 0 when as many frames put it on a surface.
 * The viewer's Clear haze slider hides splats whose score reaches a threshold (DECISIONS.md:
 * a threshold of 2 removed 5.6% of scan 8's splats and much of the fog seen from a step back).
 */
object Haze {
    private const val SCALE = 4
    private const val WINDOW = 2 // cells each side: 5 x 5
    private const val MIN_Z = 0.1f

    fun scores(centers: FloatArray, points: FloatArray, frames: List<KeyframeInfo>): ByteArray {
        val n = centers.size / 3
        val through = IntArray(n)
        val on = IntArray(n)
        var depth = FloatArray(0)
        var tmp = FloatArray(0)
        val cam = FloatArray(3)
        for (f in frames) {
            val w = f.width / SCALE
            val h = f.height / SCALE
            if (w <= 0 || h <= 0) continue
            if (depth.size != w * h) { depth = FloatArray(w * h); tmp = FloatArray(w * h) }
            depth.fill(Float.POSITIVE_INFINITY)
            val m = Transforms.matrix(f.pose)
            val fx = f.intrinsics[0] / SCALE; val fy = f.intrinsics[1] / SCALE
            val cx = f.intrinsics[2] / SCALE; val cy = f.intrinsics[3] / SCALE
            fun project(xs: FloatArray, i: Int): Int {
                // World to camera: Rᵀ (p - t). OpenGL camera: looks down -z, y up.
                val dx = xs[i * 3] - m[0][3]; val dy = xs[i * 3 + 1] - m[1][3]; val dz = xs[i * 3 + 2] - m[2][3]
                cam[0] = m[0][0] * dx + m[1][0] * dy + m[2][0] * dz
                cam[1] = m[0][1] * dx + m[1][1] * dy + m[2][1] * dz
                cam[2] = -(m[0][2] * dx + m[1][2] * dy + m[2][2] * dz)
                val z = cam[2]
                if (z < MIN_Z) return -1
                val u = cx + fx * cam[0] / z
                val v = cy - fy * cam[1] / z
                if (u < 0f || v < 0f || u >= w || v >= h) return -1
                return v.toInt() * w + u.toInt()
            }
            for (i in 0 until points.size / 3) {
                val cell = project(points, i)
                if (cell >= 0 && cam[2] < depth[cell]) depth[cell] = cam[2]
            }
            minFilter(depth, tmp, w, h)
            for (i in 0 until n) {
                val cell = project(centers, i)
                if (cell < 0) continue
                val d = depth[cell]
                if (d == Float.POSITIVE_INFINITY) continue
                val margin = max(0.15f, 0.08f * d)
                val z = cam[2]
                if (z < d - margin) through[i]++ else if (z <= d + margin) on[i]++
            }
        }
        return ByteArray(n) { i -> if (through[i] > on[i]) through[i].coerceAtMost(127).toByte() else 0 }
    }

    /** Smallest value within [WINDOW] cells (a square), in place; rows then columns. */
    private fun minFilter(a: FloatArray, tmp: FloatArray, w: Int, h: Int) {
        for (y in 0 until h) for (x in 0 until w) {
            var m = Float.POSITIVE_INFINITY
            for (k in max(0, x - WINDOW)..minOf(w - 1, x + WINDOW)) { val v = a[y * w + k]; if (v < m) m = v }
            tmp[y * w + x] = m
        }
        for (y in 0 until h) for (x in 0 until w) {
            var m = Float.POSITIVE_INFINITY
            for (k in max(0, y - WINDOW)..minOf(h - 1, y + WINDOW)) { val v = tmp[k * w + x]; if (v < m) m = v }
            a[y * w + x] = m
        }
    }

    /** Slider position (0 = off, up to [LEVELS]) to the score a splat needs to be hidden. */
    fun threshold(level: Int): Int = if (level <= 0) Int.MAX_VALUE else LEVELS + 1 - level

    const val LEVELS = 5
}
