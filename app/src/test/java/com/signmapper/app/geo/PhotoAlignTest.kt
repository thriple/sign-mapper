package com.signmapper.app.geo

import com.signmapper.app.export.KeyframeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.cos
import kotlin.math.sin

class PhotoAlignTest {
    private val w = 960; private val h = 540
    private val k = floatArrayOf(690f, 690f, 480f, 270f)

    /** A camera at [c] looking at the origin (OpenGL pose: looks down -Z, +Y up). */
    private fun lookAt(c: DoubleArray): FloatArray {
        val f = DoubleArray(3) { -c[it] }.let { v -> val l = Math.sqrt(v.sumOf { it * it }); DoubleArray(3) { v[it] / l } }
        val up = doubleArrayOf(0.0, 1.0, 0.0)
        val r = cross(f, up).let { v -> val l = Math.sqrt(v.sumOf { it * it }); DoubleArray(3) { v[it] / l } }
        val u = cross(r, f)
        // Columns: right, up, back (-f).
        val m = doubleArrayOf(r[0], u[0], -f[0], r[1], u[1], -f[1], r[2], u[2], -f[2])
        val tr = m[0] + m[4] + m[8]
        val s = Math.sqrt(tr + 1) * 2
        return floatArrayOf(c[0].toFloat(), c[1].toFloat(), c[2].toFloat(),
            ((m[7] - m[5]) / s).toFloat(), ((m[2] - m[6]) / s).toFloat(), ((m[3] - m[1]) / s).toFloat(), (0.25 * s).toFloat())
    }

    private fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

    /** Pixel of world point [p] in a camera with [pose] and intrinsics [kk], or null behind it. */
    private fun project(pose: FloatArray, kk: FloatArray, p: DoubleArray): DoubleArray? {
        val m = com.signmapper.app.export.Transforms.matrix(pose)
        val d = DoubleArray(3) { p[it] - pose[it] }
        // Camera coordinates: Rᵀ d, OpenGL axes.
        val x = (0..2).sumOf { m[it][0] * d[it] }; val y = (0..2).sumOf { m[it][1] * d[it] }; val z = (0..2).sumOf { m[it][2] * d[it] }
        if (z > -0.1) return null
        val u = kk[2] + kk[0] * x / -z; val v = kk[3] - kk[1] * y / -z
        return if (u in 0.0..w.toDouble() && v in 0.0..h.toDouble()) doubleArrayOf(u, v) else null
    }

    @Test
    fun recoversConsistentPosesFromExactMatches() {
        val rnd = Random(7)
        val pts = List(400) { DoubleArray(3) { (rnd.nextDouble() - 0.5) * 2 } }
        val truth = List(8) { a -> val t = a * 0.12; lookAt(doubleArrayOf(3 * sin(t), 0.3 + 0.1 * cos(3.0 * a), 3 * cos(t))) }
        // Stored poses: turned up to about 0.6°, moved up to about 1 cm; focal 2% off.
        val stored = truth.map { p ->
            val q = p.copyOf()
            for (i in 0..2) q[i] += ((rnd.nextDouble() - 0.5) * 0.02).toFloat()
            for (i in 3..5) q[i] += ((rnd.nextDouble() - 0.5) * 0.01).toFloat()
            val l = Math.sqrt((3..6).sumOf { q[it].toDouble() * q[it] }).toFloat()
            for (i in 3..6) q[i] /= l
            q
        }
        val kStored = floatArrayOf(k[0] * 1.02f, k[1] * 1.02f, k[2], k[3])
        val frames = stored.map { KeyframeInfo("kf", it, kStored, w, h, 0, 1f) }
        val pairs = ArrayList<PhotoAlign.Pair>()
        for (i in truth.indices) for (j in i + 1 until truth.size) {
            val a = ArrayList<Double>(); val b = ArrayList<Double>()
            for (p in pts) {
                val u = project(truth[i], k, p) ?: continue
                val v = project(truth[j], k, p) ?: continue
                a += u[0]; a += u[1]; b += v[0]; b += v[1]
            }
            pairs += PhotoAlign.Pair(i, j, a.toDoubleArray(), b.toDoubleArray())
        }
        val r = PhotoAlign.fit(frames, DoubleArray(frames.size) { 1.0 }, pairs)
        assertNotNull(r)
        r!!
        assertTrue("before ${r.beforePx}", r.beforePx > 2)
        assertTrue("after ${r.afterPx}", r.afterPx < 0.2)
        assertEquals(1 / 1.02, r.focalScale, 0.01)
    }

    @Test
    fun brightensDarkPhotosOnly() {
        val rnd = Random(3)
        // Four stops under: codes around 20 to 40 of 255.
        val dark = Gray(64, 64, ByteArray(64 * 64) { (20 + rnd.nextInt(20)).toByte() })
        val lifted = PhotoAlign.brighten(dark)
        val median = lifted.px.map { it.toInt() and 0xFF }.sorted()[64 * 32]
        assertTrue("median $median", median in 80..100)
        // Order kept: darker stays darker.
        assertTrue(lifted.at(0, 0) >= 0)
        val a = PhotoAlign.brighten(Gray(2, 1, byteArrayOf(20, 30)))
        assertTrue(a.at(0, 0) < a.at(1, 0))
        // A well-exposed photo is left as it is.
        val bright = Gray(64, 64, ByteArray(64 * 64) { (100 + rnd.nextInt(60)).toByte() })
        assertTrue(PhotoAlign.brighten(bright) === bright)
    }
}
