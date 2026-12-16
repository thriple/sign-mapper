package com.signmapper.app.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FarTest {
    @Test
    fun skyBinDirections() {
        // Straight up is the top row, level and looking down -Z is the middle of the picture.
        assertEquals(0, Far.skyBin(0f, 1f, 0f) / Far.SKY_W)
        assertEquals(Far.SKY_H / 2 * Far.SKY_W + Far.SKY_W / 2, Far.skyBin(0f, 0f, -1f))
        // +X (to the right of -Z) is a quarter turn further along.
        assertEquals(Far.SKY_W * 3 / 4, Far.skyBin(1f, 0f, 0f) % Far.SKY_W)
    }

    @Test
    fun fillSpreadsIntoGapsAndDarkensBelow() {
        val w = 16; val h = 8
        val sum = FloatArray(w * h * 3)
        val count = FloatArray(w * h)
        // One blue bin above the horizon; everything else unseen.
        val i = 1 * w + 3
        sum[i * 3 + 2] = 200f * 4; count[i] = 4f
        val out = Far.fill(sum, count, w, h)
        assertEquals(200, out[i] and 0xFF)
        // Unseen bins above the horizon take the blue too; the bottom row is darker.
        assertTrue((out[2 * w + 10] and 0xFF) > 150)
        assertTrue((out[(h - 1) * w + 10] and 0xFF) < 100)
    }

    @Test
    fun fuzzyColoursAreMarked() {
        val p = Far.Painter(floatArrayOf(0f, 0f, -2f))
        val c = p.colors(intArrayOf(0xFF102030.toInt()))
        assertTrue(Far.isFuzzy(c[0]))
        assertEquals(0x102030, c[0] and 0xFFFFFF)
        assertFalse(Far.isFuzzy(0xFF102030.toInt()))
        assertFalse(Far.isFuzzy(0))
        assertNull(p.sky()) // nothing painted
    }

    @Test
    fun painterSeesPointAndSky() {
        // A camera at the origin looking down -Z; one fuzzy point 3 m ahead; no depth anywhere.
        val pose = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 1f)
        val depth = DepthImage(16, 9, 8f, 8f, 8f, 4.5f, ShortArray(16 * 9), ByteArray(16 * 9))
        val pic = Rgb(640, 360, IntArray(640 * 360) { 0xFF4080C0.toInt() })
        val p = Far.Painter(floatArrayOf(0f, 0f, -3f))
        p.add(Far.View(pose, depth, pic, floatArrayOf(320f, 320f, 320f, 180f)))
        assertEquals(0x4080C0, p.colors(intArrayOf(0))[0] and 0xFFFFFF)
        // A 90°-wide view covers about 1/4 of the longitudes and 1/2 the latitudes above the horizon: over 2%.
        val sky = p.sky()!!
        assertEquals(0x4080C0, sky.px[Far.skyBin(0f, 0.2f, -1f)] and 0xFFFFFF)
    }
}
