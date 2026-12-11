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
    fun skipsPlanesSeenNearlyEdgeOnAndTheirVeryEdges() {
        // From 10 cm above the floor, looking 10° down: lands 0.58 m ahead, well inside the outline,
        // but the view is too close to edge-on to trust.
        val low = floatArrayOf(0f, 0.1f, 0.9f)
        assertEquals(-1f, PlaneFill.hit(low, floatArrayOf(0f, -0.17f, -0.985f), listOf(floor)), 0f)
        // Straight down 3 cm inside the floor's edge: too close to the edge.
        assertEquals(-1f, PlaneFill.hit(floatArrayOf(0.97f, 1f, 0f), floatArrayOf(0f, -1f, 0f), listOf(floor)), 0f)
        assertEquals(1f, PlaneFill.hit(floatArrayOf(0.9f, 1f, 0f), floatArrayOf(0f, -1f, 0f), listOf(floor)), 1e-5f)
    }

    @Test
    fun missesOutsideTheOutlinesAndBehind() {
        assertEquals(-1f, PlaneFill.hit(eye, floatArrayOf(0.8f, 0f, -0.6f), listOf(floor, wall)), 0f) // wall ends at x = 2
        assertEquals(-1f, PlaneFill.hit(eye, floatArrayOf(0f, 0f, 1f), listOf(floor, wall)), 0f)
        assertEquals(-1f, PlaneFill.hit(eye, floatArrayOf(0f, 1f, 0f), listOf(floor, wall)), 0f)
    }
}
