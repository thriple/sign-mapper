package com.signmapper.app.geo

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class UprightTest {
    /** A camera rolled by [deg] about its viewing axis (z), counterclockwise as seen from behind. */
    private fun rolled(deg: Double): FloatArray {
        val h = Math.toRadians(deg) / 2
        return floatArrayOf(0f, 0f, 0f, 0f, 0f, sin(h).toFloat(), cos(h).toFloat())
    }

    @Test fun level() = assertEquals(0, Upright.degrees(rolled(0.0)))

    // Phone held in portrait: the sensor's right edge points up, so turn the image a quarter counterclockwise.
    @Test fun portrait() = assertEquals(270, Upright.degrees(rolled(90.0)))

    @Test fun otherWays() {
        assertEquals(90, Upright.degrees(rolled(-90.0)))
        assertEquals(180, Upright.degrees(rolled(180.0)))
    }
}
