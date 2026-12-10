package com.signmapper.app.splat

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import com.signmapper.app.geo.YawTransform
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln
import kotlin.math.sqrt

class SplatCloudTest {
    private val names = listOf("x", "y", "z", "scale_0", "scale_1", "scale_2", "opacity", "rot_0", "rot_1", "rot_2", "rot_3",
        "f_dc_0", "f_dc_1", "f_dc_2") + (0 until 9).map { "f_rest_$it" }

    /** A PLY laid out as Brush writes it. */
    private fun ply(rows: List<FloatArray>): ByteArray {
        val h = StringBuilder("ply\nformat binary_little_endian 1.0\ncomment Exported from Brush\nelement vertex ${rows.size}\n")
        names.forEach { h.append("property float ").append(it).append('\n') }
        h.append("end_header\n")
        val body = ByteBuffer.allocate(rows.size * names.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        rows.forEach { r -> r.forEach { body.putFloat(it) } }
        return h.toString().toByteArray() + body.array()
    }

    private fun row(x: Float, opacityLogit: Float, rot: FloatArray = floatArrayOf(1f, 0f, 0f, 0f)) = FloatArray(names.size).also {
        it[0] = x; it[1] = 2f; it[2] = 3f
        it[3] = ln(1f); it[4] = ln(2f); it[5] = ln(3f)
        it[6] = opacityLogit
        rot.copyInto(it, 7)
        it[11] = 1f; it[12] = 0f; it[13] = -1f
        for (k in 0 until 9) it[14 + k] = k.toFloat() // R: 0 1 2, G: 3 4 5, B: 6 7 8
    }

    @Test fun readsBrushLayout() {
        val c = SplatCloud.parse(ply(listOf(row(1f, 0f))))
        assertEquals(1, c.count)
        assertArrayEquals(floatArrayOf(1f, 2f, 3f), c.centers, 1e-6f)
        val t = c.texels
        assertArrayEquals(floatArrayOf(1f, 2f, 3f), t.copyOfRange(0, 3), 1e-6f)
        assertArrayEquals(floatArrayOf(1f, 0f, 0f, 4f), t.copyOfRange(4, 8), 1e-5f) // xx xy xz yy
        assertArrayEquals(floatArrayOf(0f, 9f), t.copyOfRange(8, 10), 1e-5f) // yz zz
        assertArrayEquals(floatArrayOf(0.5f + 0.28209479f, 0.5f, 0.5f - 0.28209479f, 0.5f), t.copyOfRange(12, 16), 1e-5f)
        // Coefficient 1 as r g b, then 2, then 3.
        assertArrayEquals(floatArrayOf(0f, 3f, 6f), t.copyOfRange(16, 19), 0f)
        assertArrayEquals(floatArrayOf(1f, 4f, 7f), t.copyOfRange(20, 23), 0f)
        assertArrayEquals(floatArrayOf(2f, 5f, 8f), t.copyOfRange(24, 27), 0f)
    }

    @Test fun rotationTurnsTheCovariance() {
        val s = sqrt(0.5f)
        val c = SplatCloud.parse(ply(listOf(row(0f, 0f, floatArrayOf(s, 0f, 0f, s))))) // 90° about z
        assertEquals(4f, c.texels[4], 1e-5f) // xx takes the y scale
        assertEquals(1f, c.texels[7], 1e-5f)
        assertEquals(9f, c.texels[9], 1e-5f)
    }

    @Test fun dropsInvisibleSplats() {
        val c = SplatCloud.parse(ply(listOf(row(1f, -20f), row(5f, 0f))))
        assertEquals(1, c.count)
        assertEquals(5f, c.centers[0], 0f)
        assertEquals(SplatCloud.FLOATS, c.texels.size)
    }

    @Test fun sortsFarthestFirst() {
        val centers = floatArrayOf(0f, 0f, -1f, 0f, 0f, -5f, 0f, 0f, -3f, 0f, 0f, 2f)
        val order = IntArray(4)
        SplatSorter(4).sort(centers, floatArrayOf(0f, 0f, -1f), order) // looking down −z
        assertArrayEquals(intArrayOf(1, 2, 0, 3), order)
    }

    @Test fun filterKeepsMatchingSplatsWithTheirData() {
        val c = SplatCloud.parse(ply(listOf(row(1f, 0f), row(5f, 0f), row(9f, 0f))))
        val f = c.filter { x, _, _ -> x > 3f }
        assertEquals(2, f.count)
        assertArrayEquals(floatArrayOf(5f, 2f, 3f, 9f, 2f, 3f), f.centers, 0f)
        assertEquals(9f, f.texels[SplatCloud.FLOATS], 0f)
        assertEquals(c, c.filter { _, _, _ -> true })
    }

    @Test fun packsSmallForTheHtmlPage() {
        val s = sqrt(0.5f)
        val p = SplatPack.pack(ply(listOf(row(1f, 0f, floatArrayOf(-s, 0f, 0f, -s)), row(5f, 0f), row(9f, -20f))), null)
        assertEquals(2, p.count) // the invisible one is dropped
        assertEquals(2 * PackedSplats.BYTES, p.data.size)
        fun u8(i: Int) = p.data[i].toInt() and 255
        fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
        // Second splat at x = 5: the far end of the box.
        assertEquals(5f, p.min[0] + u16(PackedSplats.BYTES) / 65535f * p.span[0], 1e-3f)
        // Scale 2 (log 0.69) survives within a step.
        val log = PackedSplats.LOG_MIN + u8(7) / 255f * (PackedSplats.LOG_MAX - PackedSplats.LOG_MIN)
        assertEquals(ln(2f), log, 0.06f)
        // Rotation flipped to w >= 0: (-s, 0, 0, -s) becomes (s, 0, 0, s).
        assertEquals(90, p.data[9].toInt()); assertEquals(90, p.data[12].toInt())
        // Colour r = 0.5 + C0, opacity 0.5.
        assertEquals((0.5f + 0.28209479f) * 255f, u8(13).toFloat(), 1f)
        assertEquals(128, u8(16))
    }

    @Test fun movingTurnsShapeAndViewColour() {
        val a = 0.7f
        val q = floatArrayOf(0.8f, 0.2f, -0.4f, 0.3f)
        val c = SplatCloud.parse(ply(listOf(row(1f, 0f, q)))).moved(YawTransform(a, 1f, 2f, 3f))
        // Centre: turned, then shifted.
        val out = FloatArray(3)
        YawTransform(a, 1f, 2f, 3f).apply(1f, 2f, 3f, out)
        assertArrayEquals(out, c.centers, 1e-5f)
        // Covariance: same as a splat whose rotation is the yaw quaternion times q.
        val hw = kotlin.math.cos(a / 2); val hy = kotlin.math.sin(a / 2)
        val expected = FloatArray(8)
        SplatCloud.covariance(1f, 2f, 3f, hw * q[0] - hy * q[2], hw * q[1] + hy * q[3], hw * q[2] + hy * q[0], hw * q[3] - hy * q[1], expected, 0)
        assertArrayEquals(expected.copyOfRange(0, 6), c.texels.copyOfRange(4, 10), 1e-4f)
        // View colour: looking along R d after the move gives what looking along d gave before.
        val before = SplatCloud.parse(ply(listOf(row(1f, 0f, q))))
        fun shade(t: FloatArray, dx: Float, dy: Float, dz: Float) =
            FloatArray(3) { ch -> -dy * t[16 + ch] + dz * t[20 + ch] - dx * t[24 + ch] }
        val d = floatArrayOf(0.48f, 0.6f, 0.64f)
        val cs = kotlin.math.cos(a); val sn = kotlin.math.sin(a)
        assertArrayEquals(shade(before.texels, d[0], d[1], d[2]), shade(c.texels, cs * d[0] + sn * d[2], d[1], -sn * d[0] + cs * d[2]), 1e-4f)
    }

    @Test fun joinAndPackLinkedScans() {
        val bytes = ply(listOf(row(1f, 0f)))
        val j = SplatCloud.join(listOf(SplatCloud.parse(bytes), SplatCloud.parse(bytes).moved(YawTransform(0f, 10f, 0f, 0f))))
        assertEquals(2, j.count)
        assertEquals(11f, j.centers[3], 1e-6f)
        val p = SplatPack.pack(listOf(bytes to null, bytes to YawTransform(0f, 10f, 0f, 0f)), null)
        assertEquals(2, p.count)
        assertEquals(1f, p.min[0], 1e-6f)
        assertEquals(10f, p.span[0], 1e-6f)
    }
}
