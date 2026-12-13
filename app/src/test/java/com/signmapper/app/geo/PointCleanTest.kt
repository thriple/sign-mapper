package com.signmapper.app.geo

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PointCleanTest {
    /** A 100 x 80 depth image that sees a flat wall [wallM] metres straight ahead, fully sure. */
    private fun wall(wallM: Float) = DepthImage(
        100, 80, 80f, 80f, 50f, 40f,
        ShortArray(100 * 80) { (wallM * 1000).toInt().toShort() }, ByteArray(100 * 80) { 255.toByte() },
    )

    // Cameras at the origin and 20 cm to the side, looking down -z (identity rotation).
    private val views = listOf(
        floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 1f) to wall(3f),
        floatArrayOf(0.2f, 0f, 0f, 0f, 0f, 0f, 1f) to wall(3f),
    )

    @Test fun dropsPointsSeenThroughKeepsTheWall() {
        val pts = floatArrayOf(
            0.1f, 0.1f, -3f,   // on the wall
            0.1f, 0f, -1.5f,   // floating in front of it
            0f, 0.2f, -3.1f,   // on the wall, within the margin
            5f, 0f, -3f,       // outside both views: no evidence, kept
        )
        val keep = PointClean.keep(pts, null, views)
        assertArrayEquals(booleanArrayOf(true, false, true, true), keep)
    }

    @Test fun oneFramePointsGoUnlessADepthImageConfirmsThem() {
        val pts = floatArrayOf(
            0.1f, 0.1f, -3f,   // one frame, but on the measured wall: kept
            5f, 0f, -3f,       // one frame, nothing confirms: dropped
            5f, 0f, -2f,       // three frames: kept
        )
        val hits = byteArrayOf(1, 1, 3)
        assertArrayEquals(booleanArrayOf(true, false, true), PointClean.keep(pts, hits, views))
    }

    @Test fun unsureAndEdgeDepthIsIgnored() {
        val d = wall(3f)
        d.conf.fill(10)
        val pts = floatArrayOf(0.1f, 0f, -1.5f)
        assertTrue(PointClean.keep(pts, null, listOf(views[0].first to d, views[1].first to d))[0])
        val e = wall(3f)
        e.mm[40 * 100 + 51] = 1000 // a near pixel next to the one the point lands on
        assertEquals(0f, e.sureAt(50, 40))
    }

    @Test fun depthFileRoundTrip() {
        val d = wall(2.5f)
        val back = DepthImage.fromBytes(d.toBytes())
        assertEquals(100, back.width); assertEquals(80, back.height); assertEquals(50f, back.cx)
        assertArrayEquals(d.mm, back.mm)
        assertArrayEquals(d.conf, back.conf)
        assertFalse(back.sureAt(50, 40) == 0f)
    }
}
