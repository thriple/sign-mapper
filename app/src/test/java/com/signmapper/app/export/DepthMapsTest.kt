package com.signmapper.app.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthMapsTest {
    // 1920×1440 photo, camera at the origin looking down -Z (identity pose).
    private val kf = KeyframeInfo("kf.jpg", floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 1f), floatArrayOf(1500f, 1500f, 960f, 720f), 1920, 1440, 0L, 1f)

    /** A wall of points every 3 cm at depth [d], covering x, y in [lo, hi]. */
    private fun wall(d: Float, lo: Float, hi: Float): FloatArray {
        val out = ArrayList<Float>()
        var x = lo
        while (x <= hi) { var y = lo; while (y <= hi) { out += x; out += y; out += -d; y += 0.03f }; x += 0.03f }
        return out.toFloatArray()
    }

    @Test
    fun wallDepthAndOcclusion() {
        // A far wall at 3 m and a near patch at 1 m in the middle (its points 3 cm apart).
        val pts = wall(3f, -3f, 3f) + wall(1f, -0.1f, 0.1f)
        val map = DepthMaps.render(kf, pts)!!
        val w = DepthMaps.WIDTH
        val h = map.size / w
        assertEquals(192, h)
        // Centre sees the near patch; a corner the far wall.
        assertEquals(1000.0, map[(h / 2) * w + w / 2].toDouble(), 5.0)
        assertEquals(3000.0, map[10 * w + 10].toDouble(), 5.0)
        // The far wall never shows through the near patch.
        for (y in h / 2 - 5..h / 2 + 5) for (x in w / 2 - 5..w / 2 + 5) {
            val v = map[y * w + x].toInt()
            assertTrue("pixel $x,$y = $v", v == 0 || v < 1100)
        }
    }

    @Test
    fun tooLittleKnownGivesNoMap() {
        assertNull(DepthMaps.render(kf, wall(2f, -0.05f, 0.05f)))
    }

    @Test
    fun encodesHeader() {
        val b = DepthMaps.encode(shortArrayOf(1, 2, 3, 4, 5, 6), 3, 2)
        assertEquals("MDEP", String(b, 0, 4))
        assertEquals(12 + 12, b.size)
        assertEquals(3, b[4].toInt())
        assertEquals(2, b[8].toInt())
        assertEquals(5, b[20].toInt())
    }
}
