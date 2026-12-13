package com.signmapper.app.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class FlatFacesTest {
    private val rnd = Random(3)
    private val turn = Math.toRadians(30.0)
    private val c = cos(turn).toFloat()
    private val s = sin(turn).toFloat()

    // Room coordinates (u across, y up, w across) to world, turned 30 degrees and moved.
    private fun add(out: MutableList<Float>, u: Float, y: Float, w: Float) {
        val n = { rnd.nextGaussian().toFloat() * 0.015f }
        val uu = u + n(); val yy = y + n(); val ww = w + n()
        out += uu * c - ww * s + 1.3f; out += yy - 1.4f; out += uu * s + ww * c - 0.7f
    }

    private fun toRoom(p: FloatArray, i: Int): Triple<Float, Float, Float> {
        val x = p[i * 3] - 1.3f; val z = p[i * 3 + 2] + 0.7f
        return Triple(x * c + z * s, p[i * 3 + 1] + 1.4f, -x * s + z * c)
    }

    /** A 5 x 4 m room, 2.6 m tall, sampled every 4 cm, with a door, a table and stray points. */
    private fun scene(): FloatArray {
        val out = ArrayList<Float>()
        var a = 0f
        while (a <= 5f) {
            var y = 0f
            while (y <= 2.6f) {
                add(out, a, y, 0f)
                // Door in the far wall: 1 m wide, 2.1 m tall, open.
                if (!(a in 2f..3f && y < 2.1f)) add(out, a, y, 4f)
                y += 0.04f
            }
            var b = 0f
            while (b <= 4f) { add(out, a, 0f, b); add(out, a, 2.6f, b); b += 0.04f }
            a += 0.04f
        }
        var b = 0f
        while (b <= 4f) {
            var y = 0f
            while (y <= 2.6f) { add(out, 0f, y, b); add(out, 5f, y, b); y += 0.04f }
            b += 0.04f
        }
        // Table top 1.2 x 0.7 m at 0.75 m, in the middle.
        var u = 1.9f
        while (u <= 3.1f) { var w = 1.65f; while (w <= 2.35f) { add(out, u, 0.75f, w); w += 0.04f }; u += 0.04f }
        repeat(300) { add(out, rnd.nextFloat() * 5f, rnd.nextFloat() * 2.6f, rnd.nextFloat() * 4f) }
        return out.toFloatArray()
    }

    @Test fun findsWallsFloorAndCeilingAndSnapsOntoThem() {
        val pts = scene()
        val r = FlatFaces.snap(pts, null)
        assertEquals(30, r.angleDeg)
        assertEquals(6, r.faces.size)
        val n = r.points.size / 3
        assertTrue("kept $n of ${pts.size / 3}", n > pts.size / 3 * 8 / 10)
        for (i in 0 until n) {
            val (u, y, w) = toRoom(r.points, i)
            val onFace = minOf(abs(u), abs(u - 5f), abs(w), abs(w - 4f), abs(y), abs(y - 2.6f))
            assertTrue("point $u $y $w is $onFace m off a face", onFace < 0.03f)
            // Snapped exactly onto one face (its offset is within noise of the true face).
            val flat = minOf(abs(u - Math.round(u / 5f) * 5f), abs(w - Math.round(w / 4f) * 4f), abs(y - Math.round(y / 2.6f) * 2.6f))
            assertTrue(flat < 0.01f)
            // Nothing from the table or in the doorway survives.
            assertTrue(!(abs(y - 0.75f) < 0.1f && u in 1.8f..3.2f && w in 1.5f..2.5f))
            assertTrue(!(abs(w - 4f) < 0.1f && u in 2.1f..2.9f && y in 0.1f..2.0f))
        }
    }

    @Test fun emptyInput() {
        assertEquals(0, FlatFaces.snap(FloatArray(0), IntArray(0)).points.size)
    }
}
