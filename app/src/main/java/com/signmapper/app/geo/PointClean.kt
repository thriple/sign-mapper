package com.signmapper.app.geo

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

/**
 * ARCore's raw depth for one keyframe: millimetres along the view axis and confidence (0–255), in
 * sensor orientation like the keyframe photo; [fx]..[cy] in this image's pixels.
 */
class DepthImage(
    val width: Int, val height: Int,
    val fx: Float, val fy: Float, val cx: Float, val cy: Float,
    val mm: ShortArray, val conf: ByteArray,
) {
    /** Farthest depth trusted, mm: [INDOOR_MM], [OUTDOOR_MM] for Outdoor scans or [CLOSE_MM] for Close-up ones. Not saved in the file. */
    var maxMm: Int = INDOOR_MM

    fun toBytes(): ByteArray {
        val b = ByteBuffer.allocate(4 + 8 + 16 + width * height * 3).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(MAGIC).putInt(width).putInt(height).putFloat(fx).putFloat(fy).putFloat(cx).putFloat(cy)
        for (v in mm) b.putShort(v)
        b.put(conf)
        return b.array()
    }

    /** Sure depth in metres at a pixel, or 0 when unsure, out of range or on an edge. */
    fun sureAt(u: Int, v: Int): Float = depthAt(u, v, MIN_CONF, maxMm)

    /**
     * Depth in metres at a pixel with confidence at least [minConf] and at most [farMm] away, or 0
     * (also on an edge).
     */
    fun depthAt(u: Int, v: Int, minConf: Int, farMm: Int): Float {
        if (u < 1 || v < 1 || u >= width - 1 || v >= height - 1) return 0f
        val i = v * width + u
        if ((conf[i].toInt() and 0xFF) < minConf) return 0f
        val d = mm[i].toInt() and 0xFFFF
        if (d < 200 || d > farMm) return 0f
        // Edges between near and far are smeared ("flying pixels"): skip a jump over 8%.
        for (n in intArrayOf(i - 1, i + 1, i - width, i + width)) {
            val o = mm[n].toInt() and 0xFFFF
            if (o != 0 && abs(o - d) > d * 8 / 100) return 0f
        }
        return d / 1000f
    }

    companion object {
        private const val MAGIC = 0x4D444550 // "MDEP"
        const val MIN_CONF = 200
        /** ARCore's depth is best within 5 m. Outdoors, sure readings of a building wall at 5-8 m were
         *  still within 10 cm two times in three (DECISIONS.md 2026-12-15); farther ones were noise. */
        const val INDOOR_MM = 5000
        const val CLOSE_MM = 1500
        const val OUTDOOR_MM = 8000

        fun fromBytes(bytes: ByteArray): DepthImage {
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(b.int == MAGIC) { "not a depth file" }
            val w = b.int; val h = b.int
            val fx = b.float; val fy = b.float; val cx = b.float; val cy = b.float
            val mm = ShortArray(w * h) { b.short }
            val conf = ByteArray(w * h).also { b.get(it) }
            return DepthImage(w, h, fx, fy, cx, cy, mm, conf)
        }
    }
}

/**
 * Cleans a finished scan's points:
 * - **See-through**: a point is projected into every keyframe's depth image. Clearly in front of
 *   the measured surface (by max(15 cm, 8%), as Clear haze) means the camera saw through it; on the
 *   surface means confirmed. Points seen through in 2+ frames, and more often than confirmed, go.
 * - **One-frame points**: measured in only one camera frame ([hits] < 2) and never confirmed by a
 *   keyframe's depth: mostly noise. Kept when there are no hits (older scans).
 */
object PointClean {
    /** [views]: keyframe pose (tx ty tz qx qy qz qw, OpenGL camera) with its depth image. */
    fun keep(points: FloatArray, hits: ByteArray?, views: List<Pair<FloatArray, DepthImage>>): BooleanArray {
        val n = points.size / 3
        val through = IntArray(n)
        val on = IntArray(n)
        for ((pose, depth) in views) {
            val tx = pose[0]; val ty = pose[1]; val tz = pose[2]
            val qx = pose[3]; val qy = pose[4]; val qz = pose[5]; val qw = pose[6]
            // Rotation matrix rows (camera to world); world to camera is its transpose.
            val r00 = 1 - 2 * (qy * qy + qz * qz); val r01 = 2 * (qx * qy - qz * qw); val r02 = 2 * (qx * qz + qy * qw)
            val r10 = 2 * (qx * qy + qz * qw); val r11 = 1 - 2 * (qx * qx + qz * qz); val r12 = 2 * (qy * qz - qx * qw)
            val r20 = 2 * (qx * qz - qy * qw); val r21 = 2 * (qy * qz + qx * qw); val r22 = 1 - 2 * (qx * qx + qy * qy)
            for (i in 0 until n) {
                val dx = points[i * 3] - tx; val dy = points[i * 3 + 1] - ty; val dz = points[i * 3 + 2] - tz
                val z = -(r02 * dx + r12 * dy + r22 * dz)
                if (z < 0.1f) continue
                val x = r00 * dx + r10 * dy + r20 * dz
                val y = r01 * dx + r11 * dy + r21 * dz
                val u = (depth.cx + depth.fx * x / z).toInt()
                val v = (depth.cy - depth.fy * y / z).toInt()
                val d = depth.sureAt(u, v)
                if (d == 0f) continue
                val margin = max(0.15f, 0.08f * d)
                if (z < d - margin) through[i]++ else if (z <= d + margin) on[i]++
            }
        }
        return BooleanArray(n) { i ->
            val seenThrough = through[i] >= 2 && through[i] > on[i]
            val oneFrame = hits != null && (hits[i].toInt() and 0xFF) < 2 && on[i] == 0
            !seenThrough && !oneFrame
        }
    }
}
