package com.signmapper.app.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class DriftTest {
    /** A marker pose at (x, y, z) whose pattern's x axis points along [heading] (radians, about y). */
    private fun pose(x: Float, y: Float, z: Float, heading: Float): FloatArray {
        // Rotation about y by -heading puts the x axis at atan2(z, x) = heading.
        val h = -heading / 2
        return floatArrayOf(x, y, z, 0f, sin(h), 0f, cos(h))
    }

    /** What a drifted scan sees: the true world turned by [angle] and shifted by (dx, 0, dz). */
    private fun drifted(p: FloatArray, angle: Float, dx: Float, dz: Float) =
        Drift.moved(p, YawTransform(angle, dx, 0f, dz))

    private val marker = pose(2f, 0.5f, -1f, 0.3f)

    @Test
    fun noReturnNoCorrection() {
        assertNull(Drift.solve(listOf(Sighting(3, 4f, marker), Sighting(3, 6f, marker))))
    }

    @Test
    fun returnToAMarkerUndoesTheDrift() {
        val seenAgain = drifted(marker, 0.02f, 0.06f, -0.03f)
        val d = Drift.solve(listOf(Sighting(3, 5f, marker), Sighting(3, 100f, seenAgain)))!!
        assertEquals(1, d.anchors.size)
        // At the return, the marker lands back where it was first seen.
        val fixed = Drift.moved(seenAgain, d.at(100f))
        for (i in 0..2) assertEquals(marker[i], fixed[i], 1e-4f)
        assertEquals(Align.heading(marker), Align.heading(fixed), 1e-4f)
        // A wall point recorded on the return, drifted the same way, goes back too.
        val wall = floatArrayOf(3f, 1f, -2f)
        val wallSeen = FloatArray(3).also { YawTransform(0.02f, 0.06f, 0f, -0.03f).apply(wall[0], wall[1], wall[2], it) }
        val out = FloatArray(3)
        d.at(120f).apply(wallSeen[0], wallSeen[1], wallSeen[2], out)
        for (i in 0..2) assertEquals(wall[i], out[i], 1e-4f)
        // Nothing at the start, about half way at half time, unknown times untouched.
        assertEquals(0f, d.at(0f).tx, 1e-6f)
        assertEquals(d.anchors[0].second.tx * 0.5f, d.at(50f).tx, 1e-5f)
        assertEquals(YawTransform.IDENTITY, d.at(-1f))
        val moved = kotlin.math.hypot(kotlin.math.hypot(seenAgain[0] - marker[0], seenAgain[1] - marker[1]), seenAgain[2] - marker[2])
        assertEquals(moved * 100f, d.largestCm, 0.01f)
    }

    @Test
    fun sightingsWithinAVisitCountOnce() {
        // Seen for a few seconds, then again on the way out: only the second visit is a return.
        val again = drifted(marker, 0f, 0.05f, 0f)
        val d = Drift.solve(listOf(
            Sighting(1, 10f, marker), Sighting(1, 11f, marker), Sighting(1, 13f, marker),
            Sighting(1, 60f, again), Sighting(1, 61f, again),
        ))!!
        assertEquals(1, d.anchors.size)
        assertEquals(61f, d.anchors[0].first, 0f)
    }

    @Test
    fun wildSightingsAreIgnored() {
        val far = drifted(marker, 0f, 3f, 0f)
        assertNull(Drift.solve(listOf(Sighting(1, 10f, marker), Sighting(1, 60f, far))))
    }

    @Test
    fun aVisitAveragesItsLastSightings() {
        // The return visit's last three sightings jitter ±2 cm around the drifted marker; an
        // earlier one in the same visit (more than 1.5 s before its end) is ignored.
        val seen = drifted(marker, 0f, 0.10f, 0f)
        fun jitter(dx: Float) = seen.copyOf().also { it[0] += dx }
        val d = Drift.solve(listOf(
            Sighting(3, 5f, marker),
            Sighting(3, 97f, jitter(0.5f)),
            Sighting(3, 98.6f, jitter(0.02f)), Sighting(3, 99.2f, jitter(-0.02f)), Sighting(3, 99.8f, jitter(0f)),
        ))!!
        val fixed = Drift.moved(seen, d.at(99.8f))
        for (i in 0..2) assertEquals(marker[i], fixed[i], 1e-3f)
    }

    @Test
    fun averagePoseKeepsRotationsOnOneSide() {
        val a = pose(0f, 0f, 0f, 0.1f)
        val b = pose(2f, 0f, 0f, 0.1f).also { for (i in 3..6) it[i] = -it[i] } // same rotation, other sign
        val m = Drift.averagePose(listOf(a, b))
        assertEquals(1f, m[0], 1e-6f)
        assertEquals(0.1f, Align.heading(m), 1e-4f)
    }
}
