package com.signmapper.app.splat

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Starting splats for training, from a scan's coloured points (PocketGS-style "prior-conditioned"
 * start). Pure Kotlin, no Android.
 *
 * Each point becomes a soft Gaussian lying along the local surface: the surface direction comes from
 * the point's nearest neighbours (the normal is the direction they spread least in), it is as wide as
 * the neighbour spacing and [thickness] times as thin along the normal. It starts mostly see-through
 * ([opacity]), so the start is a faint, smooth surface, not a set of coloured discs; training then sets
 * every splat's colour, opacity, size and shape from the photos.
 */
object SplatInit {
    class Settings(
        /** Neighbours used for the surface direction. */
        val neighbours: Int = 10,
        /** Thickness along the normal, as a fraction of the width. */
        val thickness: Float = 0.2f,
        /** Starting opacity (0..1). Standard 3DGS starts at 0.1. */
        val opacity: Float = 0.1f,
        /** Width = this × mean neighbour distance (Brush's own default is half the spacing). */
        val widthFactor: Float = 0.5f,
        /**
         * Sparse scans (close-ups: ARCore keeps about one point per 2–3 cm) start from at least this
         * many splats: each surface splat is split into a k × k grid of smaller ones over the same
         * patch. 0 = one splat per point. The app uses 50k (ScanStore.prepareSplatDataset).
         */
        val minSplats: Int = 0,
        /** Most pieces per side when splitting (k ≤ this). */
        val maxSplit: Int = 6,
    )

    /** One splat: position, unit quaternion (w, x, y, z), standard deviations, colour 0..1. */
    class Splat(
        val x: Float, val y: Float, val z: Float,
        val qw: Float, val qx: Float, val qy: Float, val qz: Float,
        val sx: Float, val sy: Float, val sz: Float,
        val r: Float, val g: Float, val b: Float,
    )

    /**
     * [points]: x, y, z per point (metres). [colors]: ARGB per point, 0 = no colour (grey), or null.
     */
    fun build(points: FloatArray, colors: IntArray?, settings: Settings = Settings()): List<Splat> {
        val n = points.size / 3
        if (n == 0) return emptyList()
        val grid = Grid(points, cellFor(points))
        val idx = IntArray(settings.neighbours)
        val dist = FloatArray(settings.neighbours)
        val cov = DoubleArray(6)
        val split = if (settings.minSplats > n) min(settings.maxSplit, ceil(sqrt(settings.minSplats.toDouble() / n)).toInt()) else 1
        val out = ArrayList<Splat>(n * split * split)
        for (i in 0 until n) {
            val px = points[i * 3]; val py = points[i * 3 + 1]; val pz = points[i * 3 + 2]
            val k = grid.nearest(i, idx, dist)
            val c = colors?.getOrNull(i) ?: 0
            val (r, g, b) = if (c == 0) Triple(0.5f, 0.5f, 0.5f)
            else Triple(((c shr 16) and 255) / 255f, ((c shr 8) and 255) / 255f, (c and 255) / 255f)

            if (k < 3) {
                // Too few neighbours for a surface: a small round splat.
                val s = if (k > 0) dist.take(k).average().toFloat() * settings.widthFactor else grid.cell * 0.25f
                out += Splat(px, py, pz, 1f, 0f, 0f, 0f, s, s, s, r, g, b)
                continue
            }
            // Covariance of the neighbours around their centroid.
            var mx = 0.0; var my = 0.0; var mz = 0.0
            for (j in 0 until k) { val q = idx[j] * 3; mx += points[q]; my += points[q + 1]; mz += points[q + 2] }
            mx /= k; my /= k; mz /= k
            cov.fill(0.0)
            for (j in 0 until k) {
                val q = idx[j] * 3
                val dx = points[q] - mx; val dy = points[q + 1] - my; val dz = points[q + 2] - mz
                cov[0] += dx * dx; cov[1] += dx * dy; cov[2] += dx * dz
                cov[3] += dy * dy; cov[4] += dy * dz; cov[5] += dz * dz
            }
            val axes = eigenAxes(cov) // columns: largest, middle, smallest spread
            val width = max(dist.take(k).average().toFloat() * settings.widthFactor, 1e-4f)
            val q = matToQuat(axes)
            if (split == 1) {
                out += Splat(px, py, pz, q[0], q[1], q[2], q[3], width, width, width * settings.thickness, r, g, b)
                continue
            }
            // The patch this point stands for (about one neighbour spacing, 2 × width, across) as a
            // split × split grid along the surface; each piece as wide as its share, same thinness.
            val side = 2 * width
            val w2 = width / split
            for (a in 0 until split) for (bb in 0 until split) {
                val du = ((a + 0.5f) / split - 0.5f) * side
                val dv = ((bb + 0.5f) / split - 0.5f) * side
                out += Splat(
                    px + (axes[0] * du + axes[1] * dv).toFloat(),
                    py + (axes[3] * du + axes[4] * dv).toFloat(),
                    pz + (axes[6] * du + axes[7] * dv).toFloat(),
                    q[0], q[1], q[2], q[3], w2, w2, w2 * settings.thickness, r, g, b,
                )
            }
        }
        return out
    }

    /** A standard 3DGS PLY (what Brush, SuperSplat etc. read): log scales, logit opacity, SH DC colour. */
    fun toPly(splats: List<Splat>, opacity: Float): ByteArray {
        val props = listOf("x", "y", "z", "f_dc_0", "f_dc_1", "f_dc_2", "opacity",
            "scale_0", "scale_1", "scale_2", "rot_0", "rot_1", "rot_2", "rot_3")
        val header = buildString {
            append("ply\nformat binary_little_endian 1.0\n")
            append("element vertex ${splats.size}\n")
            props.forEach { append("property float $it\n") }
            append("end_header\n")
        }
        val buf = ByteBuffer.allocate(splats.size * props.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        val logit = ln(opacity / (1 - opacity))
        for (s in splats) {
            buf.putFloat(s.x); buf.putFloat(s.y); buf.putFloat(s.z)
            buf.putFloat((s.r - 0.5f) / SH_C0); buf.putFloat((s.g - 0.5f) / SH_C0); buf.putFloat((s.b - 0.5f) / SH_C0)
            buf.putFloat(logit)
            buf.putFloat(ln(s.sx)); buf.putFloat(ln(s.sy)); buf.putFloat(ln(s.sz))
            buf.putFloat(s.qw); buf.putFloat(s.qx); buf.putFloat(s.qy); buf.putFloat(s.qz)
        }
        val out = ByteArrayOutputStream()
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(buf.array())
        return out.toByteArray()
    }

    private const val SH_C0 = 0.2820948f

    /** Grid cell: about twice the typical point spacing, so the 27 cells around a point hold its neighbours. */
    private fun cellFor(points: FloatArray): Float {
        val n = points.size / 3
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        for (i in 0 until n) {
            val x = points[i * 3]; val y = points[i * 3 + 1]; val z = points[i * 3 + 2]
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
            if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
        }
        // Points lie on surfaces: spacing ≈ sqrt(area / n), with area ~ the box's largest face.
        val dims = floatArrayOf(maxX - minX, maxY - minY, maxZ - minZ).sortedDescending()
        val spacing = sqrt(max(dims[0] * dims[1], 1e-6f) / n)
        return (spacing * 2.5f).coerceIn(0.01f, 0.5f)
    }

    /** Uniform hash grid for nearest-neighbour queries. */
    private class Grid(val p: FloatArray, val cell: Float) {
        private val cells = HashMap<Long, IntArray>()

        init {
            val lists = HashMap<Long, MutableList<Int>>()
            for (i in 0 until p.size / 3) lists.getOrPut(key(cx(i), cy(i), cz(i))) { ArrayList(4) }.add(i)
            for ((k, v) in lists) cells[k] = v.toIntArray()
        }

        private fun c(v: Float) = floor(v / cell).toInt()
        private fun cx(i: Int) = c(p[i * 3]); private fun cy(i: Int) = c(p[i * 3 + 1]); private fun cz(i: Int) = c(p[i * 3 + 2])
        private fun key(x: Int, y: Int, z: Int): Long =
            ((x.toLong() and 0x1FFFFF) shl 42) or ((y.toLong() and 0x1FFFFF) shl 21) or (z.toLong() and 0x1FFFFF)

        /** Fills [idx]/[dist] with up to idx.size nearest other points within the 3×3×3 cells; returns the count. */
        fun nearest(i: Int, idx: IntArray, dist: FloatArray): Int {
            val k = idx.size
            var count = 0
            val x = p[i * 3]; val y = p[i * 3 + 1]; val z = p[i * 3 + 2]
            val gx = c(x); val gy = c(y); val gz = c(z)
            for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
                val list = cells[key(gx + dx, gy + dy, gz + dz)] ?: continue
                for (j in list) {
                    if (j == i) continue
                    val ex = p[j * 3] - x; val ey = p[j * 3 + 1] - y; val ez = p[j * 3 + 2] - z
                    val d = sqrt(ex * ex + ey * ey + ez * ez)
                    if (count < k) {
                        // Insert in order.
                        var m = count++
                        while (m > 0 && dist[m - 1] > d) { dist[m] = dist[m - 1]; idx[m] = idx[m - 1]; m-- }
                        dist[m] = d; idx[m] = j
                    } else if (d < dist[k - 1]) {
                        var m = k - 1
                        while (m > 0 && dist[m - 1] > d) { dist[m] = dist[m - 1]; idx[m] = idx[m - 1]; m-- }
                        dist[m] = d; idx[m] = j
                    }
                }
            }
            return count
        }
    }

    /**
     * Eigenvectors of a symmetric 3×3 matrix given as (xx, xy, xz, yy, yz, zz), by Jacobi rotations.
     * Returns a row-major 3×3 whose columns are the axes sorted by eigenvalue, largest first, forming a
     * right-handed frame.
     */
    internal fun eigenAxes(c: DoubleArray): DoubleArray {
        val a = arrayOf(
            doubleArrayOf(c[0], c[1], c[2]),
            doubleArrayOf(c[1], c[3], c[4]),
            doubleArrayOf(c[2], c[4], c[5]),
        )
        val v = arrayOf(doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(0.0, 0.0, 1.0))
        repeat(30) {
            var off = abs(a[0][1]) + abs(a[0][2]) + abs(a[1][2])
            if (off < 1e-15) return@repeat
            for ((pIdx, qIdx) in listOf(0 to 1, 0 to 2, 1 to 2)) {
                val apq = a[pIdx][qIdx]
                if (abs(apq) < 1e-18) continue
                val theta = (a[qIdx][qIdx] - a[pIdx][pIdx]) / (2 * apq)
                val t = (if (theta >= 0) 1.0 else -1.0) / (abs(theta) + sqrt(theta * theta + 1))
                val cs = 1 / sqrt(t * t + 1); val sn = t * cs
                for (r in 0..2) { // A = A·J
                    val arp = a[r][pIdx]; val arq = a[r][qIdx]
                    a[r][pIdx] = cs * arp - sn * arq; a[r][qIdx] = sn * arp + cs * arq
                }
                for (r in 0..2) { // A = Jᵀ·A
                    val apr = a[pIdx][r]; val aqr = a[qIdx][r]
                    a[pIdx][r] = cs * apr - sn * aqr; a[qIdx][r] = sn * apr + cs * aqr
                }
                for (r in 0..2) {
                    val vrp = v[r][pIdx]; val vrq = v[r][qIdx]
                    v[r][pIdx] = cs * vrp - sn * vrq; v[r][qIdx] = sn * vrp + cs * vrq
                }
            }
            off = 0.0
        }
        val order = (0..2).sortedByDescending { a[it][it] }
        val m = DoubleArray(9)
        for ((col, e) in order.withIndex()) for (r in 0..2) m[r * 3 + col] = v[r][e]
        // Make it right-handed: third column = first × second.
        m[2] = m[3] * m[7] - m[6] * m[4]
        m[5] = m[6] * m[1] - m[0] * m[7]
        m[8] = m[0] * m[4] - m[3] * m[1]
        return m
    }

    /** Rotation matrix (row-major, orthonormal, right-handed) to a unit quaternion (w, x, y, z). */
    internal fun matToQuat(m: DoubleArray): FloatArray {
        val tr = m[0] + m[4] + m[8]
        val w: Double; val x: Double; val y: Double; val z: Double
        if (tr > 0) {
            val s = sqrt(tr + 1.0) * 2
            w = 0.25 * s; x = (m[7] - m[5]) / s; y = (m[2] - m[6]) / s; z = (m[3] - m[1]) / s
        } else if (m[0] > m[4] && m[0] > m[8]) {
            val s = sqrt(1.0 + m[0] - m[4] - m[8]) * 2
            w = (m[7] - m[5]) / s; x = 0.25 * s; y = (m[1] + m[3]) / s; z = (m[2] + m[6]) / s
        } else if (m[4] > m[8]) {
            val s = sqrt(1.0 + m[4] - m[0] - m[8]) * 2
            w = (m[2] - m[6]) / s; x = (m[1] + m[3]) / s; y = 0.25 * s; z = (m[5] + m[7]) / s
        } else {
            val s = sqrt(1.0 + m[8] - m[0] - m[4]) * 2
            w = (m[3] - m[1]) / s; x = (m[2] + m[6]) / s; y = (m[5] + m[7]) / s; z = 0.25 * s
        }
        val len = sqrt(w * w + x * x + y * y + z * z)
        return floatArrayOf((w / len).toFloat(), (x / len).toFloat(), (y / len).toFloat(), (z / len).toFloat())
    }
}
