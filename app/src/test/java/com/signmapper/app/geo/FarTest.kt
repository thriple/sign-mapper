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

    @Test
    fun skyMaskKeepsThingsWithPointsAndWhiteNotJoinedToSky() {
        // Level camera at the origin looking down -Z, 120 x 60 picture (row 30 is the horizon), no depth anywhere.
        val w = 120; val h = 60
        val pose = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 1f)
        val k = floatArrayOf(60f, 60f, 60f, 30f)
        val depth = DepthImage(16, 8, 8f, 8f, 8f, 4f, ShortArray(16 * 8), ByteArray(16 * 8))
        val blue = 0xFF6496E6.toInt(); val white = 0xFFF0F0F0.toInt(); val grey = 0xFF5A5A5A.toInt()
        val px = IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            when {
                x in 50..70 && y in 10..45 -> white // a white car, measured by the scan's points
                y in 24..29 && x in 100..110 -> white // a white wall at eye level, under grey roof edge
                y in 20..29 && x >= 90 -> grey
                y < 30 -> blue
                else -> grey
            }
        }
        // Points on the car, 3 m ahead.
        val pts = ArrayList<Float>()
        for (y in 10..45) for (x in 50..70) { pts += (x + 0.5f - 60f) / 60f * 3f; pts += (30f - y - 0.5f) / 60f * 3f; pts += -3f }
        val m = Far.skyMask(px, w, h, k, pose, depth, pts.toFloatArray())!!
        assertTrue(m[5 * w + 10]) // blue high up
        assertTrue(m[25 * w + 20]) // blue near the horizon, joined to it
        assertFalse(m[20 * w + 60]) // the car
        assertFalse(m[26 * w + 105]) // the white wall
        assertFalse(m[40 * w + 10]) // below the horizon
        assertNull(Far.skyMask(IntArray(w * h) { grey }, w, h, k, pose, depth, FloatArray(0)))
    }
}
