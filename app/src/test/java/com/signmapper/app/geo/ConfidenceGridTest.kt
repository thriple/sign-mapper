package com.signmapper.app.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfidenceGridTest {
    /** A flat 1 m x 1 m wall at z = -1 of 20 cm cells, one slab thick; [gap] cells get only unsure depth. */
    private fun frame(g: ConfidenceGrid, t: Float, gap: Set<Pair<Int, Int>>, sureInGap: Boolean = false) {
        for (cx in 0 until 5) for (cy in 0 until 5) for (s in 0 until 4) {
            val x = cx * 0.2f + 0.05f + s * 0.03f
            val y = cy * 0.2f + 0.05f + s * 0.03f
            for (cz in 0..1) { // two slabs deep, so inner cells have 12+ solid neighbours
                val z = -1f + cz * 0.2f + 0.1f
                val inGap = (cx to cy) in gap
                g.add(x, y, z, sure = !inGap || sureInGap, d = 1f, t = t)
            }
        }
        g.endFrame(t, 0.25f)
    }

    @Test
    fun gapInSurfaceGetsTriangleAndClearsWhenRescanned() {
        val g = ConfidenceGrid()
        val gap = setOf(2 to 2)
        for (i in 0 until 30) frame(g, i * 0.25f + 2f, gap) // seen from 2 m: not "up close"
        val w = g.warnings()
        assertTrue("a triangle on the gap", w.isNotEmpty())
        assertEquals(0.5f, w[0], 1e-4f) // centre of cell (2, 2)
        assertEquals(0.5f, w[1], 1e-4f)
        for (i in 0 until 10) frame(g, 10f + i * 0.25f, gap, sureInGap = true)
        assertEquals(0, g.warnings().size)
    }

    @Test
    fun edgeOfSurfaceGetsNoTriangle() {
        val g = ConfidenceGrid()
        for (i in 0 until 30) frame(g, i * 0.25f, setOf(0 to 0)) // corner cell: few solid neighbours
        assertEquals(0, g.warnings().size)
    }

    @Test
    fun heatmapColours() {
        assertEquals(0xFF00E5FF.toInt(), ConfidenceGrid.color(-1f))
        val red = ConfidenceGrid.color(0f)
        val green = ConfidenceGrid.color(0.9f)
        assertTrue((red shr 16 and 255) > 200 && (red shr 8 and 255) < 30)
        assertTrue((green shr 8 and 255) > 200 && (green shr 16 and 255) < 30)
    }
}

class ConfidenceGridPreviewTest {
    @Test
    fun unsureAreasGetPreviewPoints() {
        val g = ConfidenceGrid()
        for (f in 0 until 4) {
            for (i in 0 until 10) g.add(0.05f + i * 0.01f, 0.05f, -1f, sure = false, d = 1f, t = f.toFloat()) // blank wall: all unsure
            for (i in 0 until 10) g.add(1.05f + i * 0.01f, 0.05f, -1f, sure = true, d = 1f, t = f.toFloat())  // textured: all sure
            g.endFrame(f.toFloat(), 0.25f)
        }
        val (xyz, argb) = g.preview()
        assertEquals(ConfidenceGrid.PREVIEW, xyz.size / 3) // only the unsure cell, 6 samples
        assertTrue(xyz.all { it < 0.5f || it == -1f })
        assertEquals(ConfidenceGrid.color(0f), argb[0])
    }
}

class ConfidenceGridClearTest {
    @Test
    fun clearedTriangleIsReportedBrieflyForThePop() {
        val g = ConfidenceGrid()
        fun frame(t: Float, sureGap: Boolean) {
            for (cx in 0 until 5) for (cy in 0 until 5) for (cz in 0..1) for (s in 0 until 4) {
                val gap = cx == 2 && cy == 2
                g.add(cx * 0.2f + 0.05f + s * 0.03f, cy * 0.2f + 0.05f + s * 0.03f, -1f + cz * 0.2f + 0.1f, sure = !gap || sureGap, d = 2f, t = t)
            }
            g.endFrame(t, 0.25f)
        }
        for (i in 0 until 30) frame(i * 0.25f, false)
        val shown = g.warnings().size / 3
        assertTrue(shown > 0)
        var t = 8f
        while (g.warnings().isNotEmpty()) { frame(t, true); t += 0.25f }
        assertEquals(shown, g.justCleared(t).size / 4)
        assertEquals(0, g.justCleared(t + 1f).size / 4)
    }
}
