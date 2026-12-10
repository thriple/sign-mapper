package com.signmapper.app.splat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class SplatInitTest {
    /** Rotates v by unit quaternion (w, x, y, z). */
    private fun rotate(q: FloatArray, v: FloatArray): FloatArray {
        val (w, x, y, z) = q.toList()
        val m = arrayOf(
            floatArrayOf(1 - 2 * (y * y + z * z), 2 * (x * y - w * z), 2 * (x * z + w * y)),
            floatArrayOf(2 * (x * y + w * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w * x)),
            floatArrayOf(2 * (x * z - w * y), 2 * (y * z + w * x), 1 - 2 * (x * x + y * y)),
        )
        return FloatArray(3) { r -> m[r][0] * v[0] + m[r][1] * v[1] + m[r][2] * v[2] }
    }

    /** A grid of points on a plane through the origin with the given unit normal, 4 cm apart. */
    private fun plane(nx: Float, ny: Float, nz: Float): FloatArray {
        // Two directions in the plane.
        val a = if (abs(nx) < 0.9f) floatArrayOf(1f, 0f, 0f) else floatArrayOf(0f, 1f, 0f)
        var ux = a[1] * nz - a[2] * ny; var uy = a[2] * nx - a[0] * nz; var uz = a[0] * ny - a[1] * nx
        val l = sqrt(ux * ux + uy * uy + uz * uz); ux /= l; uy /= l; uz /= l
        val vx = ny * uz - nz * uy; val vy = nz * ux - nx * uz; val vz = nx * uy - ny * ux
        val pts = ArrayList<Float>()
        for (i in -10..10) for (j in -10..10) {
            val s = i * 0.04f; val t = j * 0.04f
            pts += s * ux + t * vx; pts += s * uy + t * vy; pts += s * uz + t * vz
        }
        return pts.toFloatArray()
    }

    @Test
    fun thinAxisFollowsTheSurfaceNormal() {
        for (n in listOf(floatArrayOf(0f, 1f, 0f), floatArrayOf(1f, 0f, 0f), floatArrayOf(0.6f, 0f, 0.8f), floatArrayOf(0.48f, 0.6f, 0.64f))) {
            val splats = SplatInit.build(plane(n[0], n[1], n[2]), null)
            val mid = splats[splats.size / 2] // a point away from the edges
            assertTrue(mid.sz < mid.sx * 0.5f)
            val local = rotate(floatArrayOf(mid.qw, mid.qx, mid.qy, mid.qz), floatArrayOf(0f, 0f, 1f))
            val dot = abs(local[0] * n[0] + local[1] * n[1] + local[2] * n[2])
            assertEquals("normal ${n.toList()}", 1f, dot, 1e-3f)
        }
    }

    @Test
    fun widthFollowsSpacingAndColoursCarryOver() {
        val pts = plane(0f, 1f, 0f)
        val red = IntArray(pts.size / 3) { 0xFFFF0000.toInt() }
        val mid = SplatInit.build(pts, red)[pts.size / 6]
        // 10 nearest on a 4 cm grid average about 5.6 cm; width is half that.
        assertTrue(mid.sx in 0.02f..0.035f)
        assertEquals(1f, mid.r, 1e-6f); assertEquals(0f, mid.g, 1e-6f)
    }

    @Test
    fun sparseScansSplitIntoSmallerSplatsOnTheSurface() {
        val pts = plane(0f, 1f, 0f) // 441 points on the floor plane
        val one = SplatInit.build(pts, null)
        val split = SplatInit.build(pts, null, SplatInit.Settings(minSplats = 4000))
        // ceil(sqrt(4000 / 441)) = 4 pieces a side.
        assertEquals(one.size * 16, split.size)
        val mid = split.size / 2
        val parent = one[mid / 16]
        val pieces = split.subList(mid / 16 * 16, mid / 16 * 16 + 16)
        for (p in pieces) {
            assertEquals(0f, p.y, 1e-4f) // stays on the surface
            assertEquals(parent.sx / 4, p.sx, 1e-6f)
            assertTrue(kotlin.math.hypot(p.x - parent.x, p.z - parent.z) <= 1.1f * parent.sx) // corners: 0.75·√2 widths out
        }
        // Centred on the parent point.
        assertEquals(parent.x, pieces.map { it.x }.average().toFloat(), 1e-4f)
        assertEquals(parent.z, pieces.map { it.z }.average().toFloat(), 1e-4f)
        // Dense enough already: no split.
        assertEquals(one.size, SplatInit.build(pts, null, SplatInit.Settings(minSplats = 100)).size)
    }

    @Test
    fun loneAndUncolouredPointsGetSmallGreySplats() {
        val s = SplatInit.build(floatArrayOf(0f, 0f, 0f, 5f, 5f, 5f), intArrayOf(0, 0))
        assertEquals(2, s.size)
        assertEquals(0.5f, s[0].r, 1e-6f)
        assertEquals(s[0].sx, s[0].sz, 1e-9f)
    }

    @Test
    fun plyHasAStandardHeaderAndOneRecordPerSplat() {
        val splats = SplatInit.build(plane(0f, 1f, 0f), null)
        val ply = SplatInit.toPly(splats, 0.1f)
        val text = String(ply, 0, 400, Charsets.US_ASCII)
        assertTrue(text.startsWith("ply\nformat binary_little_endian 1.0\nelement vertex ${splats.size}\n"))
        val headerEnd = text.indexOf("end_header\n") + "end_header\n".length
        assertEquals(headerEnd + splats.size * 14 * 4, ply.size)
    }

    @Test
    fun eigenAxesAreSortedAndRightHanded() {
        val m = SplatInit.eigenAxes(doubleArrayOf(1.0, 0.0, 0.0, 9.0, 0.0, 4.0))
        // Largest spread is y, then z, then x.
        assertEquals(1.0, abs(m[3]), 1e-9); assertEquals(1.0, abs(m[7]), 1e-9); assertEquals(1.0, abs(m[2]), 1e-9)
        val det = m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])
        assertEquals(1.0, det, 1e-9)
    }
}
