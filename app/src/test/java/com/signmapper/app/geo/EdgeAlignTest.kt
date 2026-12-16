package com.signmapper.app.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class EdgeAlignTest {
    private val w = 480
    private val h = 270
    private val f = 345f

    /** Camera at (x, 0, 0) turned [yaw] about up, looking down -z at a patterned wall at z = -1. */
    private fun pose(x: Float, yaw: Double = 0.0, dy: Float = 0f) =
        floatArrayOf(x, dy, 0f, 0f, sin(yaw / 2).toFloat(), 0f, cos(yaw / 2).toFloat())

    private fun pattern(x: Double, y: Double) = sin(31 * x) * sin(23 * y) + 0.6 * sin(17 * x + 29 * y) > 0.2

    private fun picture(p: FloatArray): Gray {
        val r = Level.rotation(p)
        val px = ByteArray(w * h)
        for (v in 0 until h) for (u in 0 until w) {
            val cx = (u + 0.5 - w / 2.0) / f; val cy = (h / 2.0 - (v + 0.5)) / f
            val dx = r[0] * cx + r[1] * cy - r[2]; val dy = r[3] * cx + r[4] * cy - r[5]; val dz = r[6] * cx + r[7] * cy - r[8]
            val t = (-1.0 - p[2]) / dz
            px[v * w + u] = if (pattern(p[0] + t * dx, p[1] + t * dy)) 200.toByte() else 40
        }
        return Gray(w, h, px)
    }

    private fun depth(p: FloatArray): DepthImage {
        val dw = 80; val dh = 45; val df = f * dw / w
        val r = Level.rotation(p)
        val mm = ShortArray(dw * dh) { i ->
            val cx = (i % dw + 0.5 - dw / 2.0) / df; val cy = (dh / 2.0 - (i / dw + 0.5)) / df
            val dz = r[6] * cx + r[7] * cy - r[8]
            ((-1.0 - p[2]) / dz * 1000).toInt().toShort() // along the view axis: unit z in camera space
        }
        return DepthImage(dw, dh, df, df, dw / 2f, dh / 2f, mm, ByteArray(dw * dh) { 255.toByte() })
    }

    private fun views(truth: List<FloatArray>, start: List<FloatArray>) = truth.indices.map { i ->
        val pic = picture(truth[i]); val d = depth(truth[i])
        SlamView(i.toFloat(), start[i], start[i], { d }, image = { pic }, fullWidth = w, intrinsics = floatArrayOf(f, f, w / 2f, h / 2f))
    }

    private fun dist(a: FloatArray, b: FloatArray) = sqrt((0..2).sumOf { ((a[it] - b[it]) * (a[it] - b[it])).toDouble() })

    @Test fun knockedKeyframeIsPulledBack() {
        val truth = (0 until 7).map { pose(it * 0.05f) }
        val start = truth.map { it.copyOf() }.toMutableList()
        start[3] = pose(0.15f + 0.006f, Math.toRadians(0.3), dy = -0.004f)
        val r = EdgeAlign.run(views(truth, start))
        val before = dist(start[3], truth[3]); val after = dist(r.poses[3], truth[3])
        val turnBefore = Math.toDegrees(Level.turn(start[3], truth[3])); val turnAfter = Math.toDegrees(Level.turn(r.poses[3], truth[3]))
        assertTrue("shift ${before * 100} -> ${after * 100} cm", after < before * 0.5)
        assertTrue("turn $turnBefore -> $turnAfter°", turnAfter < turnBefore * 0.5)
        for (i in truth.indices) if (i != 3) assertTrue("keyframe $i moved ${dist(r.poses[i], truth[i]) * 100} cm", dist(r.poses[i], truth[i]) < 0.003)
    }

    @Test fun nothingMovesWhenAllAgree() {
        val truth = (0 until 5).map { pose(it * 0.05f) }
        val r = EdgeAlign.run(views(truth, truth))
        assertEquals(0, r.moved)
    }

    @Test fun quaternionRoundTrip() {
        for (p in listOf(pose(0f, 0.4), pose(0f, 3.0), floatArrayOf(0f, 0f, 0f, 0.5f, 0.5f, 0.5f, 0.5f))) {
            val q = EdgeAlign.quaternion(Level.rotation(p))
            val dot = (0..3).sumOf { q[it] * p[3 + it] }
            assertEquals(1.0, kotlin.math.abs(dot), 1e-6)
        }
    }
}
