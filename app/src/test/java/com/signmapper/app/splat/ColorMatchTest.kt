package com.signmapper.app.splat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ColorMatchTest {
    private val w = 200
    private val h = 100
    private val intr = floatArrayOf(100f, 100f, 100f, 50f)
    private val identity = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 1f)

    /** A wall 2 m in front of the camera, grey-ish points; the frame shows it [r]/[g]/[b] times as bright. */
    private fun scene(r: Float, g: Float, b: Float): Triple<FloatArray, IntArray, IntArray> {
        val pts = ArrayList<Float>()
        val cols = ArrayList<Int>()
        val pixels = IntArray(w * h)
        for (i in 0 until 400) {
            val u = 5 + (i % 20) * 9
            val v = 5 + (i / 20) * 4
            val x = (u + 0.5f - 100f) / 100f * 2f
            val y = (50f - (v + 0.5f)) / 100f * 2f
            pts += listOf(x, y, -2f)
            val pr = 80 + i % 60; val pg = 100 + i % 40; val pb = 60 + i % 50
            cols += (0xFF shl 24) or (pr shl 16) or (pg shl 8) or pb
            pixels[v * w + u] = (0xFF shl 24) or ((pr * r).toInt() shl 16) or ((pg * g).toInt() shl 8) or (pb * b).toInt()
        }
        return Triple(pts.toFloatArray(), cols.toIntArray(), pixels)
    }

    @Test fun gainsUndoAColourCast() {
        val (pts, cols, px) = scene(1.2f, 1f, 0.8f)
        val g = ColorMatch.frameGains(pts, cols, identity, intr, w, h, px)!!
        assertEquals(1 / 1.2f, g[0], 0.02f)
        assertEquals(1f, g[1], 0.02f)
        assertEquals(1 / 0.8f, g[2], 0.03f)
    }

    @Test fun pointsBehindTheCameraAreIgnored() {
        val (pts, cols, px) = scene(1f, 1f, 1f)
        for (i in 2 until pts.size step 3) pts[i] = 2f
        assertNull(ColorMatch.frameGains(pts, cols, identity, intr, w, h, px))
    }

    @Test fun normaliseKeepsTheMedianFrameAndClamps() {
        val out = ColorMatch.normalise(listOf(floatArrayOf(1f, 2f, 1f), floatArrayOf(1.1f, 2f, 1f), null, floatArrayOf(3f, 2f, 0.1f)))
        assertEquals(1f / 1.1f, out[0][0], 1e-4f)
        assertEquals(1f, out[1][0], 1e-4f)
        assertEquals(1f, out[1][1], 1e-4f)
        assertEquals(1f, out[2][2], 1e-4f)
        assertEquals(ColorMatch.MAX_GAIN, out[3][0], 1e-4f)
        assertEquals(ColorMatch.MIN_GAIN, out[3][2], 1e-4f)
    }

    @Test fun knownExposureKeepsOnlyColourBalance() {
        val raw = listOf(floatArrayOf(1f, 1f, 1f), floatArrayOf(1.3f, 1.2f, 1.1f), floatArrayOf(1f, 1f, 1f))
        val out = ColorMatch.normalise(raw) { it == 1 }
        val lum = 0.299f * out[1][0] + 0.587f * out[1][1] + 0.114f * out[1][2]
        assertEquals(1f, lum, 1e-4f)
        assertEquals(1.3f / 1.1f, out[1][0] / out[1][2], 1e-4f)
        assertEquals(1.2f, ColorMatch.normalise(raw)[1][1], 1e-4f)
    }
}
