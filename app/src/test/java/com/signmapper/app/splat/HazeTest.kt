package com.signmapper.app.splat

import com.signmapper.app.export.KeyframeInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class HazeTest {
    // Cameras at the origin looking down -z (identity pose), a wall of points at z = -3.
    private fun frame(x: Float) = KeyframeInfo("f", floatArrayOf(x, 0f, 0f, 0f, 0f, 0f, 1f), floatArrayOf(400f, 400f, 320f, 240f), 640, 480, 0L, 0f)
    private val wall = FloatArray(61 * 61 * 3).also { a ->
        var k = 0
        for (i in -30..30) for (j in -30..30) { a[k++] = i * 0.05f; a[k++] = j * 0.05f; a[k++] = -3f }
    }

    @Test fun splatInFrontOfSeenWallIsHaze() {
        val centers = floatArrayOf(0f, 0f, -1f, 0.1f, 0.1f, -3.05f, 0f, 0f, -4f)
        val s = Haze.scores(centers, wall, listOf(frame(0f), frame(0.05f), frame(-0.05f)))
        assertEquals(3, s[0].toInt()) // floating in front of the wall in all three frames
        assertEquals(0, s[1].toInt()) // on the wall
        assertEquals(0, s[2].toInt()) // behind the wall: hidden, not seen through
    }

    @Test fun noDepthNoVerdict() {
        val s = Haze.scores(floatArrayOf(0f, 0f, -1f), FloatArray(0), listOf(frame(0f)))
        assertEquals(0, s[0].toInt())
    }

    @Test fun sliderLevels() {
        assertEquals(Int.MAX_VALUE, Haze.threshold(0))
        assertEquals(2, Haze.threshold(Haze.LEVELS - 1))
        assertEquals(1, Haze.threshold(Haze.LEVELS))
    }
}
