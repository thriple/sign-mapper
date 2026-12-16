package com.signmapper.app.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class TsdfTest {
    private val rnd = Random(5)
    private val eye = floatArrayOf(2.5f, 1.3f, 2f)

    /** Camera at [eye] turned [yaw] radians about up; pose tx ty tz qx qy qz qw. */
    private fun pose(yaw: Double) = floatArrayOf(eye[0], eye[1], eye[2], 0f, sin(yaw / 2).toFloat(), 0f, cos(yaw / 2).toFloat())

    /** Depth of the inside of a 5 x 2.6 x 4 m box (x, y, z), with [noise] metres of noise, or [fake] everywhere. */
    private fun render(p: FloatArray, noise: Float, fake: Float = 0f): DepthImage {
        val w = 80; val h = 60; val f = 60f
        val r = Tsdf.rotation(p)
        val mm = ShortArray(w * h)
        for (v in 0 until h) for (u in 0 until w) {
            val cx = (u + 0.5f - w / 2f) / f; val cy = (h / 2f - (v + 0.5f)) / f
            val dx = r[0] * cx + r[1] * cy - r[2]; val dy = r[3] * cx + r[4] * cy - r[5]; val dz = r[6] * cx + r[7] * cy - r[8]
            fun hit(o: Float, d: Float, lo: Float, hi: Float) = if (d > 0) (hi - o) / d else if (d < 0) (lo - o) / d else Float.MAX_VALUE
            val t = minOf(hit(eye[0], dx, 0f, 5f), hit(eye[1], dy, 0f, 2.6f), hit(eye[2], dz, 0f, 4f))
            val z = if (fake > 0f) fake else t + rnd.nextGaussian().toFloat() * noise
            mm[v * w + u] = (z * 1000).toInt().toShort()
        }
        return DepthImage(w, h, f, f, w / 2f, h / 2f, mm, ByteArray(w * h) { 255.toByte() })
    }

    private fun offFace(x: Float, y: Float, z: Float) = minOf(abs(x), abs(x - 5f), abs(y), abs(y - 2.6f), abs(z), abs(z - 4f))

    @Test fun fusedSurfaceIsFlatterThanTheNoisyFrames() {
        val t = Tsdf()
        for (i in 0 until 48) t.integrate(pose(i * Math.PI / 12), render(pose(i * Math.PI / 12), 0.02f))
        // One bad frame: a "surface" 1 m ahead. A single frame's evidence is below the cut.
        t.integrate(pose(0.0), render(pose(0.0), 0f, fake = 1f))
        val pts = t.extract()
        val n = pts.size / 3
        assertTrue("only $n points", n > 5000)
        val errs = FloatArray(n) { offFace(pts[it * 3], pts[it * 3 + 1], pts[it * 3 + 2]) }.sorted()
        val median = errs[n / 2]
        assertTrue("median $median m off the walls (frames had 2 cm noise)", median < 0.006f)
        assertTrue("95th percentile ${errs[n * 95 / 100]}", errs[n * 95 / 100] < 0.02f)
        // Nothing from the bad frame (1 m from the eye, far from any wall).
        for (i in 0 until n) {
            val dx = pts[i * 3] - eye[0]; val dy = pts[i * 3 + 1] - eye[1]; val dz = pts[i * 3 + 2] - eye[2]
            assertTrue(abs(sqrt(dx * dx + dy * dy + dz * dz) - 1f) > 0.2f || errs.isEmpty())
        }
    }

    /** A wall [metres] ahead of a camera at the origin looking down -z, all of it unsure (confidence 50). */
    private fun unsureWall(metres: Float): DepthImage {
        val w = 40; val h = 30
        return DepthImage(w, h, 30f, 30f, w / 2f, h / 2f, ShortArray(w * h) { (metres * 1000).toInt().toShort() }, ByteArray(w * h) { 50 })
    }

    @Test fun unsureDepthCountsOnlyWhenManyFramesAgree() {
        val still = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 1f)
        fun fused(weight: Float, frames: Int, metres: Float): FloatArray {
            val t = Tsdf(unsureWeight = weight)
            repeat(frames) { t.integrate(still, unsureWall(metres)) }
            return t.extract()
        }
        assertEquals("left out by default", 0, fused(0f, 20, 1f).size)
        assertEquals("a few frames are not enough", 0, fused(0.35f, 4, 1f).size)
        assertEquals("too far for unsure depth", 0, fused(0.35f, 20, 3f).size)
        val pts = fused(0.35f, 20, 1f)
        assertTrue("only ${pts.size / 3} points", pts.size / 3 > 100)
        for (i in 0 until pts.size / 3) assertTrue("z ${pts[i * 3 + 2]}", abs(pts[i * 3 + 2] + 1f) < 0.02f)
    }

    @Test fun nearestColour() {
        val ref = floatArrayOf(0f, 0f, 0f, 1f, 1f, 1f)
        val c = Tsdf.nearestColors(floatArrayOf(0.01f, 0f, 0f, 1f, 1.02f, 1f, 5f, 5f, 5f), ref, intArrayOf(7, 9))
        assertEquals(listOf(7, 9, 0), c.toList())
    }
}
