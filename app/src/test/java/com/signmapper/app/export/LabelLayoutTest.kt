package com.signmapper.app.export

import com.signmapper.app.export.LabelLayout.Item
import com.signmapper.app.export.LabelLayout.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabelLayoutTest {
    private fun overlap(a: LabelLayout.Placed, b: LabelLayout.Placed) =
        minOf(a.right, b.right) > maxOf(a.left, b.left) && minOf(a.bottom, b.bottom) > maxOf(a.top, b.top)

    @Test
    fun loneLineLabelSitsBesideItsMiddle() {
        val p = LabelLayout.layout(listOf(Item(Kind.LINE, 100f, 500f, 900f, 500f, 120f, 40f)), 1000f, 1000f, 10f)[0]!!
        assertEquals(500f, p.cx, 0.01f)
        assertTrue("above the line", p.bottom <= 500f)
        assertEquals(1f, p.scale)
        assertNull(p.leaderX)
    }

    @Test
    fun crowdedVerticalLinesGetLabelsThatDontOverlap() {
        // Eight vertical lines 40 px apart, each with a label 110 px wide (the truck photo).
        val items = (0 until 8).map { i -> Item(Kind.LINE, 300f + i * 40f, 300f, 300f + i * 40f, 700f, 110f, 50f) }
        val placed = LabelLayout.layout(items, 1000f, 1000f, 10f)
        placed.forEach { assertNotNull(it) }
        for (i in placed.indices) for (j in i + 1 until placed.size) {
            assertTrue("labels $i and $j overlap", !overlap(placed[i]!!, placed[j]!!))
        }
        // Most can't sit right beside their line, so they point back to it.
        assertTrue(placed.count { it!!.leaderX != null } >= 3)
        placed.forEach { assertTrue(it!!.left >= 0f && it.right <= 1000f && it.top >= 0f && it.bottom <= 1000f) }
    }

    @Test
    fun textMarksStayPutAndOthersMoveOffThem() {
        val items = listOf(
            Item(Kind.LINE, 200f, 500f, 800f, 500f, 120f, 40f),
            Item(Kind.TEXT, 500f, 465f, 500f, 465f, 300f, 40f),
        )
        val placed = LabelLayout.layout(items, 1000f, 1000f, 10f)
        assertEquals(500f, placed[1]!!.cx, 0.01f)
        assertEquals(465f, placed[1]!!.cy, 0.01f)
        assertTrue(!overlap(placed[0]!!, placed[1]!!))
    }

    @Test
    fun noLabelNoPlace() {
        assertNull(LabelLayout.layout(listOf(Item(Kind.BOX, 0f, 0f, 10f, 10f, 0f, 0f)), 100f, 100f, 1f)[0])
    }

    @Test
    fun segmentAgainstBox() {
        assertTrue(LabelLayout.segmentHitsRect(floatArrayOf(0f, 5f, 20f, 5f), 4f, 0f, 8f, 10f))
        assertTrue(!LabelLayout.segmentHitsRect(floatArrayOf(0f, 15f, 20f, 15f), 4f, 0f, 8f, 10f))
        assertTrue(LabelLayout.segmentHitsRect(floatArrayOf(6f, -5f, 6f, 50f), 4f, 0f, 8f, 10f))
    }
}
