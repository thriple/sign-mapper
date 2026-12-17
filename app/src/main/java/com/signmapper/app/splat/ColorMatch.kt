package com.signmapper.app.splat

import kotlin.math.max
import kotlin.math.min

/**
 * Evens out exposure and white balance between keyframes before splat training. The phone camera
 * re-meters and re-balances as it turns (measured on scan 8: exposure 0.88–1.11, red/blue drifting
 * ±10%), and splats trained on that come out blotchy. The scan's points carry colours averaged over
 * many frames, so each frame gets the per-channel gains that bring its pixels to those colours.
 *
 * Pure Kotlin: the caller decodes the image and applies the gains (see ScanStore.prepareSplatDataset).
 */
object ColorMatch {
    const val MIN_GAIN = 0.7f
    const val MAX_GAIN = 1.4f
    private const val MIN_SAMPLES = 50
    private const val MAX_POINTS = 20000

    /**
     * Gains (r, g, b) to multiply this frame's pixels by, or null when too few points land on it.
     * [pose]: tx ty tz qx qy qz qw, camera to world, camera looking down −z with y up (ARCore).
     * [intrinsics]: fx fy cx cy for a [width]×[height] image. [pixels]: ARGB, row by row.
     * [colors]: ARGB per point, 0 = no colour.
     */
    fun frameGains(
        points: FloatArray, colors: IntArray, pose: FloatArray, intrinsics: FloatArray,
        width: Int, height: Int, pixels: IntArray,
    ): FloatArray? {
        val n = min(points.size / 3, colors.size)
        if (n == 0) return null
        val m = worldToCamera(pose)
        val fx = intrinsics[0]; val fy = intrinsics[1]; val cx = intrinsics[2]; val cy = intrinsics[3]
        val step = max(1, n / MAX_POINTS)
        val ratios = Array(3) { FloatArray(n / step + 1) }
        var k = 0
        var i = 0
        while (i < n) {
            val c = colors[i]
            val x = points[i * 3]; val y = points[i * 3 + 1]; val z = points[i * 3 + 2]
            i += step
            if (c == 0) continue
            val pr = (c shr 16) and 255; val pg = (c shr 8) and 255; val pb = c and 255
            if (pr + pg + pb < 30) continue
            val zc = m[8] * x + m[9] * y + m[10] * z + m[11]
            if (zc > -0.3f || zc < -4f) continue
            val xc = m[0] * x + m[1] * y + m[2] * z + m[3]
            val yc = m[4] * x + m[5] * y + m[6] * z + m[7]
            val u = (fx * xc / -zc + cx).toInt()
            val v = (cy - fy * yc / -zc).toInt()
            if (u < 0 || v < 0 || u >= width || v >= height) continue
            val p = pixels[v * width + u]
            val r = (p shr 16) and 255; val g = (p shr 8) and 255; val b = p and 255
            if (min(r, min(g, b)) < 10 || max(r, max(g, b)) > 245) continue // too dark to trust, or clipped
            if (pr == 0 || pg == 0 || pb == 0) continue
            ratios[0][k] = pr.toFloat() / r
            ratios[1][k] = pg.toFloat() / g
            ratios[2][k] = pb.toFloat() / b
            k++
        }
        if (k < MIN_SAMPLES) return null
        return FloatArray(3) { median(ratios[it], k) }
    }

    /**
     * Divides each channel by its median over the frames, so the frames agree with each other
     * without shifting the whole scan's colour, then clamps. Frames with no gains get 1, 1, 1.
     * [exposureKnown]: frames whose recorded exposure the splat trainer evens out itself; these keep
     * only the colour balance part of their gains (brightness unchanged), so dark photos aren't
     * brightened twice.
     */
    fun normalise(gains: List<FloatArray?>, exposureKnown: (Int) -> Boolean = { false }): List<FloatArray> {
        val known = gains.filterNotNull()
        if (known.isEmpty()) return gains.map { floatArrayOf(1f, 1f, 1f) }
        val mid = FloatArray(3) { ch -> known.map { it[ch] }.sorted()[known.size / 2] }
        return gains.mapIndexed { i, g ->
            if (g == null) return@mapIndexed floatArrayOf(1f, 1f, 1f)
            val n = FloatArray(3) { g[it] / mid[it] }
            val lum = if (exposureKnown(i)) 0.299f * n[0] + 0.587f * n[1] + 0.114f * n[2] else 1f
            FloatArray(3) { (n[it] / lum).coerceIn(MIN_GAIN, MAX_GAIN) }
        }
    }

    /** Row-major 3×4 world-to-camera matrix from a camera-to-world [pose]. */
    internal fun worldToCamera(pose: FloatArray): FloatArray {
        val tx = pose[0]; val ty = pose[1]; val tz = pose[2]
        val x = pose[3]; val y = pose[4]; val z = pose[5]; val w = pose[6]
        // Rotation R (camera to world); its transpose takes world to camera.
        val r00 = 1 - 2 * (y * y + z * z); val r01 = 2 * (x * y - z * w); val r02 = 2 * (x * z + y * w)
        val r10 = 2 * (x * y + z * w); val r11 = 1 - 2 * (x * x + z * z); val r12 = 2 * (y * z - x * w)
        val r20 = 2 * (x * z - y * w); val r21 = 2 * (y * z + x * w); val r22 = 1 - 2 * (x * x + y * y)
        return floatArrayOf(
            r00, r10, r20, -(r00 * tx + r10 * ty + r20 * tz),
            r01, r11, r21, -(r01 * tx + r11 * ty + r21 * tz),
            r02, r12, r22, -(r02 * tx + r12 * ty + r22 * tz),
        )
    }

    private fun median(a: FloatArray, n: Int): Float {
        val s = a.copyOf(n)
        s.sort()
        return s[n / 2]
    }
}
