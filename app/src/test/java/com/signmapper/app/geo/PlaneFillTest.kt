package com.signmapper.app.geo

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaneFillTest {
    // A 2 m × 2 m floor at y = 0 and a wall at z = -3 (normal +z), 4 m wide, 2.5 m tall above its centre.
    private val floor = FlatPlane(
        floatArrayOf(0f, 0f, 0f), floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 1f, 0f), floatArrayOf(0f, 0f, 1f),
        floatArrayOf(-1f, -1f, 1f, -1f, 1f, 1f, -1f, 1f),
    )
    private val wall = FlatPlane(
        floatArrayOf(0f, 1.25f, -3f), floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 0f, 1f), floatArrayOf(0f, -1f, 0f),
        floatArrayOf(-2f, -1.25f, 2f, -1.25f, 2f, 1.25f, -2f, 1.25f),
    )
    private val eye = floatArrayOf(0f, 1.5f, 0f)

    @Test
    fun looksStraightAtTheWall() =
        assertEquals(3f, PlaneFill.hit(eye, floatArrayOf(0f, 0f, -1f), listOf(floor, wall)), 1e-5f)

    @Test
    fun looksDownAtTheFloor() {
        val d = floatArrayOf(0f, -0.96f, -0.28f) // lands at z = -0.4375, inside the floor
        assertEquals(1.5625f, PlaneFill.hit(eye, d, listOf(floor, wall)), 1e-4f)
    }

    @Test
    fun missesOutsideTheOutlinesAndBehind() {
        assertEquals(-1f, PlaneFill.hit(eye, floatArrayOf(0.8f, 0f, -0.6f), listOf(floor, wall)), 0f) // wall ends at x = 2
        assertEquals(-1f, PlaneFill.hit(eye, floatArrayOf(0f, 0f, 1f), listOf(floor, wall)), 0f)
        assertEquals(-1f, PlaneFill.hit(eye, floatArrayOf(0f, 1f, 0f), listOf(floor, wall)), 0f)
    }
}
