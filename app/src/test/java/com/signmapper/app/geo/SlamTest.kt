package com.signmapper.app.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class SlamTest {

    /** Camera at (x, y, z) turned [yaw] about up, then tilted down by [pitch]; pose tx ty tz qx qy qz qw. */
    private fun pose(x: Float, y: Float, z: Float, yaw: Double, pitch: Double = -0.3): FloatArray {
        // q = yaw (about Y) * pitch (about X)
        val cy = cos(yaw / 2); val sy = sin(yaw / 2); val cp = cos(pitch / 2); val sp = sin(pitch / 2)
        return floatArrayOf(x, y, z, (cy * sp).toFloat(), (sy * cp).toFloat(), (-sy * sp).toFloat(), (cy * cp).toFloat())
    }

    /** Depth of the inside of a room with a box on the floor, as ARCore would give it (160×90). */
    private fun render(p: FloatArray): DepthImage {
        val w = 160; val h = 90; val f = 114f
        val r = Level.rotation(p)
        val mm = ShortArray(w * h)
        for (v in 0 until h) for (u in 0 until w) {
            val cx = (u + 0.5f - w / 2f) / f; val cy = (h / 2f - (v + 0.5f)) / f
            val dx = r[0] * cx + r[1] * cy - r[2]; val dy = r[3] * cx + r[4] * cy - r[5]; val dz = r[6] * cx + r[7] * cy - r[8]
            fun wall(o: Float, d: Double, lo: Float, hi: Float) = if (d > 0) (hi - o) / d else if (d < 0) (lo - o) / d else Double.MAX_VALUE
            var t = minOf(wall(p[0], dx, 0f, 5f), wall(p[1], dy, 0f, 2.6f), wall(p[2], dz, 0f, 4f))
            // A 1 m box at x 1..2, z 1..2, up to 0.8 m: something not flat, so every direction is fixed.
            val tb = box(p, dx, dy, dz, floatArrayOf(1f, 0f, 1f), floatArrayOf(2f, 0.8f, 2f))
            if (tb in 0.0..t) t = tb
            mm[v * w + u] = (t * 1000).toInt().toShort() // the ray's camera z is -1, so t is the depth
        }
        return DepthImage(w, h, f, f, w / 2f, h / 2f, mm, ByteArray(w * h) { 255.toByte() })
    }

    private fun box(p: FloatArray, dx: Double, dy: Double, dz: Double, lo: FloatArray, hi: FloatArray): Double {
        var t0 = 0.0; var t1 = Double.MAX_VALUE
        val o = doubleArrayOf(p[0].toDouble(), p[1].toDouble(), p[2].toDouble()); val d = doubleArrayOf(dx, dy, dz)
        for (a in 0..2) {
            if (abs(d[a]) < 1e-12) { if (o[a] < lo[a] || o[a] > hi[a]) return -1.0; continue }
            var ta = (lo[a] - o[a]) / d[a]; var tb = (hi[a] - o[a]) / d[a]
            if (ta > tb) { val s = ta; ta = tb; tb = s }
            t0 = maxOf(t0, ta); t1 = minOf(t1, tb)
            if (t0 > t1) return -1.0
        }
        return t0
    }

    @Test
    fun icpFindsHeadingAndShiftWithATiltedCamera() {
        val a = pose(3.5f, 1.4f, 3.2f, 0.6)
        val b = pose(3.42f, 1.43f, 3.1f, 0.68)
        val truth = Level.between(a, b)
        val ta = DepthView(render(a), a)
        val tb = DepthView(render(b), b)
        // Start from a guess 3° and 6 cm off.
        val guess = Rel4(truth.yaw + 0.05, truth.dx + 0.04, truth.dy - 0.02, truth.dz + 0.04)
        val r = Icp.align(ta, tb, guess)
        assertNotNull(r)
        r!!
        assertEquals(truth.yaw, r.rel.yaw, 0.005)
        assertEquals(truth.dx, r.rel.dx, 0.01)
        assertEquals(truth.dy, r.rel.dy, 0.01)
        assertEquals(truth.dz, r.rel.dz, 0.01)
        assertTrue("inliers ${r.inlierShare}", r.inlierShare > 0.8)
    }

    @Test
    fun poseGraphClosesALoop() {
        // Walk a 2 m square in 40 steps; odometry says each corner turns 92° instead of 90°.
        val g = PoseGraph()
        val truth = ArrayList<DoubleArray>()
        var x = 0.0; var z = 0.0; var h = 0.0
        for (i in 0 until 40) {
            truth += doubleArrayOf(h, x, z)
            if (i % 10 == 9) h += Math.PI / 2
            x += 0.2 * cos(h); z -= 0.2 * sin(h)
        }
        // Start from the odometry (with its bias), as ARCore would give.
        var ox = 0.0; var oz = 0.0; var oh = 0.0
        for (i in 0 until 40) {
            g.add(oh, ox, 0.0, oz)
            if (i % 10 == 9) oh += Math.PI / 2 + 0.035
            ox += 0.2 * cos(oh); oz -= 0.2 * sin(oh)
        }
        fun rel(a: Int, b: Int): Rel4 {
            val c = cos(truth[a][0]); val s = sin(truth[a][0])
            val dx = truth[b][1] - truth[a][1]; val dz = truth[b][2] - truth[a][2]
            return Rel4(Level.wrap(truth[b][0] - truth[a][0]), c * dx - s * dz, 0.0, s * dx + c * dz)
        }
        for (i in 1 until 40) {
            val m = g.relative(i - 1, i) // the biased odometry as measured
            g.edge(i - 1, i, m, PoseGraph.info(0.03, 0.02))
        }
        val endBefore = hypot(g.position(39)[0] - truth[39][1], g.position(39)[2] - truth[39][2])
        // Seen again: the last view and the first, exactly.
        g.edge(0, 39, rel(0, 39), PoseGraph.info(0.002, 0.005), robust = true)
        g.optimize()
        val endAfter = hypot(g.position(39)[0] - truth[39][1], g.position(39)[2] - truth[39][2])
        assertTrue("before $endBefore after $endAfter", endAfter < endBefore / 5)
    }

    @Test
    fun poseGraphDropsAWrongLoop() {
        val g = PoseGraph()
        for (i in 0 until 20) g.add(0.0, i * 0.1, 0.0, 0.0)
        for (i in 1 until 20) g.edge(i - 1, i, Rel4(0.0, 0.1, 0.0, 0.0), PoseGraph.info(0.005, 0.005))
        // A false match claiming the ends are 1 m closer than they are.
        g.edge(0, 19, Rel4(0.0, 0.9, 0.0, 0.0), PoseGraph.info(0.005, 0.005), robust = true)
        g.optimize()
        assertEquals(1.9, g.position(19)[0], 0.02)
        assertTrue(g.edges.last().active.not())
    }

    @Test
    fun orbMatchesAShiftedPicture() {
        val rnd = Random(3)
        val w = 320; val h = 240
        val base = FloatArray(w * h)
        // Blobs of light and dark: corners everywhere.
        repeat(300) {
            val cx = rnd.nextInt(w); val cy = rnd.nextInt(h); val r = 3 + rnd.nextInt(10); val v = rnd.nextFloat() * 200 - 100
            for (y in maxOf(0, cy - r) until minOf(h, cy + r)) for (x in maxOf(0, cx - r) until minOf(w, cx + r)) base[y * w + x] += v
        }
        fun image(sx: Int, sy: Int) = Gray(w, h, ByteArray(w * h) { i ->
            val x = (i % w - sx).coerceIn(0, w - 1); val y = (i / w - sy).coerceIn(0, h - 1)
            (128 + base[y * w + x]).toInt().coerceIn(0, 255).toByte()
        })
        val a = Orb.detect(image(0, 0))
        val b = Orb.detect(image(12, 7))
        val m = Orb.match(a, b)
        assertTrue("matches ${m.size}", m.size > 40)
        val right = m.count { (i, j) -> abs(b[j].x - a[i].x - 12) < 1.5f && abs(b[j].y - a[i].y - 7) < 1.5f }
        assertTrue("right $right of ${m.size}", right > m.size * 0.9)
    }

    @Test
    fun correctionsBlendBetweenViews() {
        val r = Slam.interpolate(floatArrayOf(1f, 3f), listOf(YawTransform(0f, 0f, 0f, 0f), YawTransform(0.2f, 0.4f, 0f, -0.2f)), 2f)
        assertEquals(0.1f, r.angle, 1e-6f)
        assertEquals(0.2f, r.tx, 1e-6f)
        assertEquals(-0.1f, r.tz, 1e-6f)
        assertEquals(YawTransform.IDENTITY, Slam.interpolate(floatArrayOf(1f, 3f), listOf(YawTransform(1f, 1f, 1f, 1f), YawTransform.IDENTITY), -1f))
    }
}
