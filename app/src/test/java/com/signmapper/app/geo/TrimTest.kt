package com.signmapper.app.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.Random

class TrimTest {
    private val rnd = Random(7)

    /** Points on the four walls of a 4 x 3 m room, 2.5 m tall. */
    private fun room(out: MutableList<Float>, count: Int) {
        repeat(count) {
            val u = rnd.nextFloat(); val y = rnd.nextFloat() * 2.5f
            val (x, z) = when (it % 4) { 0 -> u * 4f to 0f; 1 -> u * 4f to 3f; 2 -> 0f to u * 3f; else -> 4f to u * 3f }
            out += x; out += y; out += z
        }
    }

    @Test
    fun keepsRoomDropsWindowClusterAndNoise() {
        val pts = ArrayList<Float>()
        room(pts, 20_000)
        val roomEnd = pts.size / 3
        // A tree seen through a window, 6 m outside: dense but not touching the room.
        repeat(800) { pts += 10f + rnd.nextFloat(); pts += rnd.nextFloat() * 2f; pts += 1f + rnd.nextFloat() }
        val treeEnd = pts.size / 3
        // Lone stray points scattered far away.
        repeat(50) { pts += -20f + rnd.nextFloat() * 40f; pts += rnd.nextFloat() * 10f; pts += -20f + rnd.nextFloat() * 40f }

        val keep = Trim.keep(pts.toFloatArray())
        val keptRoom = (0 until roomEnd).count { keep[it] }
        assertTrue("room kept: $keptRoom", keptRoom > roomEnd * 0.98)
        assertEquals(0, (roomEnd until treeEnd).count { keep[it] })
        assertTrue((treeEnd until pts.size / 3).count { keep[it] } <= 2)
    }

    @Test
    fun emptyInput() {
        assertEquals(0, Trim.keep(FloatArray(0)).size)
    }

    @Test fun regionHoldsTheKeptCubesAndTheMarginAroundThem() {
        val pts = floatArrayOf(0.1f, 0.1f, 0.1f, 5.1f, 0.1f, 0.1f)
        val keep = booleanArrayOf(true, false)
        val tight = Trim.region(pts, keep, cell = 0.25f, margin = 0)
        assertTrue(tight.contains(0.2f, 0.2f, 0.2f))
        assertFalse(tight.contains(0.3f, 0.1f, 0.1f)) // next cube
        assertFalse(tight.contains(5.1f, 0.1f, 0.1f)) // dropped point's cube
        assertTrue(Trim.region(pts, keep, cell = 0.25f, margin = 1).contains(0.3f, 0.1f, 0.1f))
    }
}
