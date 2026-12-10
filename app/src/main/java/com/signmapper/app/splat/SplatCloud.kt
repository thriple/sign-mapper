package com.signmapper.app.splat

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Trained splats, ready for the GPU. [texels] holds [TEXELS] RGBA floats per splat, back to back:
 *  0: centre x y z, 0
 *  1: covariance xx xy xz yy
 *  2: covariance yz zz, 0, 0
 *  3: base colour r g b (degree-0 SH, 0..1), opacity (0..1)
 *  4–6: degree-1 SH coefficients 1–3, as r g b, 0
 * Splats with almost no opacity are dropped when loading.
 */
class SplatCloud(val count: Int, val centers: FloatArray, val texels: FloatArray) {
    /** The splats whose centres pass [inside]; this cloud itself if all do. */
    fun filter(inside: (Float, Float, Float) -> Boolean): SplatCloud {
        val keep = BooleanArray(count) { inside(centers[it * 3], centers[it * 3 + 1], centers[it * 3 + 2]) }
        val n = keep.count { it }
        if (n == count) return this
        val c = FloatArray(n * 3)
        val t = FloatArray(n * FLOATS)
        var k = 0
        for (i in 0 until count) {
            if (!keep[i]) continue
            System.arraycopy(centers, i * 3, c, k * 3, 3)
            System.arraycopy(texels, i * FLOATS, t, k * FLOATS, FLOATS)
            k++
        }
        return SplatCloud(n, c, t)
    }

    companion object {
        const val TEXELS = 7
        const val FLOATS = TEXELS * 4
        private const val SH_C0 = 0.28209479f
        /** Opacity 1/255 as a logit: fainter splats are dropped. */
        private val MIN_LOGIT = ln(1f / 254f)

        /**
         * Reads a standard 3DGS PLY (binary little-endian, float properties) as Brush writes it:
         * x y z, scale_0-2 (log), opacity (logit), rot_0-3 (w x y z), f_dc_0-2, f_rest_* (channel-major).
         * SH beyond degree 1 is ignored. Throws IllegalArgumentException for anything else.
         */
        fun parse(bytes: ByteArray): SplatCloud {
            val ply = Ply(bytes)
            val row = FloatArray(ply.stride)
            // Count the visible splats first, so the arrays are made at their final size (large scans
            // have 300k splats: ~34 MB of texels, which shouldn't be held twice).
            var visible = 0
            for (i in 0 until ply.n) if (ply.opacityLogit(i) >= MIN_LOGIT) visible++
            val centers = FloatArray(visible * 3)
            val tex = FloatArray(visible * FLOATS)
            var k = 0
            for (i in 0 until ply.n) {
                ply.row(i, row)
                if (row[ply.iop] < MIN_LOGIT) continue
                val alpha = 1f / (1f + exp(-row[ply.iop]))
                centers[k * 3] = row[ply.ix]; centers[k * 3 + 1] = row[ply.iy]; centers[k * 3 + 2] = row[ply.iz]
                val o = k * FLOATS
                tex[o] = row[ply.ix]; tex[o + 1] = row[ply.iy]; tex[o + 2] = row[ply.iz]
                covariance(
                    exp(row[ply.isc[0]]), exp(row[ply.isc[1]]), exp(row[ply.isc[2]]),
                    row[ply.irot[0]], row[ply.irot[1]], row[ply.irot[2]], row[ply.irot[3]], tex, o + 4,
                )
                for (c in 0 until 3) tex[o + 12 + c] = 0.5f + SH_C0 * row[ply.idc[c]]
                tex[o + 15] = alpha
                val irest = ply.irest
                if (irest != null) for (coef in 0 until 3) for (c in 0 until 3) {
                    tex[o + 16 + coef * 4 + c] = row[irest[c * 3 + coef]]
                }
                k++
            }
            return SplatCloud(k, centers, tex)
        }

        /** Σ = R S Sᵀ Rᵀ for scales [sx] [sy] [sz] and rotation (w, x, y, z), written at [at] as xx xy xz yy yz zz 0 0. */
        internal fun covariance(sx: Float, sy: Float, sz: Float, qw: Float, qx: Float, qy: Float, qz: Float, out: FloatArray, at: Int) {
            val l = sqrt(qw * qw + qx * qx + qy * qy + qz * qz).takeIf { it > 0f } ?: 1f
            val w = qw / l; val x = qx / l; val y = qy / l; val z = qz / l
            // M = R S: column j of R times scale j.
            val m00 = (1 - 2 * (y * y + z * z)) * sx; val m01 = 2 * (x * y - w * z) * sy; val m02 = 2 * (x * z + w * y) * sz
            val m10 = 2 * (x * y + w * z) * sx; val m11 = (1 - 2 * (x * x + z * z)) * sy; val m12 = 2 * (y * z - w * x) * sz
            val m20 = 2 * (x * z - w * y) * sx; val m21 = 2 * (y * z + w * x) * sy; val m22 = (1 - 2 * (x * x + y * y)) * sz
            out[at] = m00 * m00 + m01 * m01 + m02 * m02
            out[at + 1] = m00 * m10 + m01 * m11 + m02 * m12
            out[at + 2] = m00 * m20 + m01 * m21 + m02 * m22
            out[at + 3] = m10 * m10 + m11 * m11 + m12 * m12
            out[at + 4] = m10 * m20 + m11 * m21 + m12 * m22
            out[at + 5] = m20 * m20 + m21 * m21 + m22 * m22
            out[at + 6] = 0f
            out[at + 7] = 0f
        }
    }
}

/**
 * A standard 3DGS PLY (binary little-endian, float properties) as Brush writes it: x y z,
 * scale_0-2 (log), opacity (logit), rot_0-3 (w x y z), f_dc_0-2, f_rest_* (channel-major).
 * Throws IllegalArgumentException for anything else.
 */
internal class Ply(bytes: ByteArray) {
    val n: Int
    val stride: Int
    val ix: Int; val iy: Int; val iz: Int; val iop: Int
    val isc: IntArray; val irot: IntArray; val idc: IntArray
    /** f_rest indices of degree-1 SH, channel-major (r 0–2, g 3–5, b 6–8), or null without them. */
    val irest: IntArray?
    private val buf: java.nio.FloatBuffer

    init {
        val marker = "end_header\n".toByteArray()
        var end = -1
        outer@ for (i in 0..minOf(bytes.size - marker.size, 64 * 1024)) {
            for (j in marker.indices) if (bytes[i + j] != marker[j]) continue@outer
            end = i
            break
        }
        require(end >= 0) { "not a PLY file" }
        val header = String(bytes, 0, end, Charsets.US_ASCII).lines()
        require(header.any { it.trim() == "format binary_little_endian 1.0" }) { "only binary little-endian PLY" }
        var count = -1
        val props = ArrayList<String>()
        var inVertex = false
        for (l in header) {
            val p = l.trim().split(Regex("\\s+"))
            when {
                p[0] == "element" -> { inVertex = p[1] == "vertex"; if (inVertex) count = p[2].toInt() }
                p[0] == "property" && inVertex -> {
                    require(p[1] == "float" || p[1] == "float32") { "property ${p.last()} is ${p[1]}, expected float" }
                    props += p.last()
                }
            }
        }
        require(count >= 0) { "no vertex element" }
        fun idx(name: String) = props.indexOf(name).also { require(it >= 0) { "missing $name" } }
        n = count
        stride = props.size
        ix = idx("x"); iy = idx("y"); iz = idx("z")
        isc = IntArray(3) { idx("scale_$it") }
        iop = idx("opacity")
        irot = IntArray(4) { idx("rot_$it") }
        idc = IntArray(3) { idx("f_dc_$it") }
        val restPerChannel = props.count { it.startsWith("f_rest_") } / 3
        irest = if (restPerChannel >= 3) IntArray(9) { k -> idx("f_rest_${(k / 3) * restPerChannel + k % 3}") } else null
        val body = end + marker.size
        require(bytes.size - body >= n.toLong() * stride * 4) { "file is cut short" }
        buf = ByteBuffer.wrap(bytes, body, n * stride * 4).slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    }

    fun opacityLogit(i: Int): Float = buf.get(i * stride + iop)

    fun row(i: Int, out: FloatArray) {
        for (j in 0 until stride) out[j] = buf.get(i * stride + j)
    }
}

/**
 * Back-to-front order for blending: splats sorted by distance along the view direction, farthest
 * first. A 16-bit counting sort, fast enough for a few hundred thousand splats on a background thread.
 */
class SplatSorter(private val count: Int) {
    private val keys = IntArray(count)
    private val counts = IntArray(BUCKETS + 1)

    /**
     * [centers]: x y z per splat. [forward]: unit vector the camera looks along (world). Writes the
     * splat indices into [order], farthest first.
     */
    fun sort(centers: FloatArray, forward: FloatArray, order: IntArray) {
        val fx = forward[0]; val fy = forward[1]; val fz = forward[2]
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        for (i in 0 until count) {
            val d = fx * centers[i * 3] + fy * centers[i * 3 + 1] + fz * centers[i * 3 + 2]
            if (d < lo) lo = d
            if (d > hi) hi = d
        }
        val scale = if (hi > lo) (BUCKETS - 1) / (hi - lo) else 0f
        counts.fill(0)
        for (i in 0 until count) {
            val d = fx * centers[i * 3] + fy * centers[i * 3 + 1] + fz * centers[i * 3 + 2]
            // Farthest (largest d along forward) gets the smallest key.
            val key = ((hi - d) * scale).toInt().coerceIn(0, BUCKETS - 1)
            keys[i] = key
            counts[key + 1]++
        }
        for (b in 1..BUCKETS) counts[b] += counts[b - 1]
        for (i in 0 until count) order[counts[keys[i]]++] = i
    }

    companion object {
        const val BUCKETS = 65536
    }
}
