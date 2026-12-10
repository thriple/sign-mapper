package com.signmapper.app.splat

import com.signmapper.app.geo.YawTransform
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Splats packed small for the shared HTML file: [BYTES] bytes per splat, back to back.
 *  0–5:   x y z as uint16 (little-endian) within the box [min] .. [min] + [span]
 *  6–8:   log scale per axis as uint8 over [LOG_MIN] .. [LOG_MAX] (about 6% steps)
 *  9–12:  rotation w x y z as int8 × 127 (unit quaternion, w ≥ 0)
 *  13–15: colour r g b (degree-0 SH) as uint8
 *  16:    opacity as uint8
 * View-dependent colour (SH degree 1) is left out to keep the file small.
 */
class PackedSplats(val count: Int, val min: FloatArray, val span: FloatArray, val data: ByteArray) {
    companion object {
        const val BYTES = 17
        const val LOG_MIN = -12f
        const val LOG_MAX = 3f
    }
}

object SplatPack {
    private const val SH_C0 = 0.28209479f
    private val MIN_LOGIT = ln(1f / 254f)

    /** Packs the visible splats of a 3DGS PLY whose centres pass [inside] (all, if null). */
    fun pack(bytes: ByteArray, inside: ((Float, Float, Float) -> Boolean)? = null): PackedSplats =
        pack(listOf(bytes to null), inside)

    /**
     * Packs several scans' splats as one: each PLY moved by its transform (a linked scan's place
     * next to the viewed one; null for the viewed scan), then kept if its centre passes [inside].
     */
    fun pack(sources: List<Pair<ByteArray, YawTransform?>>, inside: ((Float, Float, Float) -> Boolean)?): PackedSplats {
        val plys = sources.map { Ply(it.first) to it.second }
        val keep = plys.map { BooleanArray(it.first.n) }
        val lo = FloatArray(3) { Float.MAX_VALUE }
        val hi = FloatArray(3) { -Float.MAX_VALUE }
        val p = FloatArray(3)
        var n = 0
        for ((j, pair) in plys.withIndex()) {
            val (ply, t) = pair
            val row = FloatArray(ply.stride)
            for (i in 0 until ply.n) {
                if (ply.opacityLogit(i) < MIN_LOGIT) continue
                ply.row(i, row)
                position(ply, row, t, p)
                if (inside != null && !inside(p[0], p[1], p[2])) continue
                keep[j][i] = true
                n++
                for (a in 0..2) { lo[a] = min(lo[a], p[a]); hi[a] = max(hi[a], p[a]) }
            }
        }
        if (n == 0) for (a in 0..2) { lo[a] = 0f; hi[a] = 1f }
        val span = FloatArray(3) { max(hi[it] - lo[it], 1e-3f) }
        val out = ByteArray(n * PackedSplats.BYTES)
        var o = 0
        for ((j, pair) in plys.withIndex()) {
            val (ply, t) = pair
            val row = FloatArray(ply.stride)
            // A turn of `angle` about the vertical axis as a quaternion, applied before each splat's own.
            val hw = if (t == null) 1f else cos(t.angle / 2)
            val hy = if (t == null) 0f else sin(t.angle / 2)
            for (i in 0 until ply.n) {
                if (!keep[j][i]) continue
                ply.row(i, row)
                o = packOne(ply, row, t, hw, hy, lo, span, out, o, p)
            }
        }
        return PackedSplats(n, lo, span, out)
    }

    private fun position(ply: Ply, row: FloatArray, t: YawTransform?, out: FloatArray) {
        val x = row[ply.ix]; val y = row[ply.iy]; val z = row[ply.iz]
        if (t == null) { out[0] = x; out[1] = y; out[2] = z } else t.apply(x, y, z, out)
    }

    private fun packOne(
        ply: Ply, row: FloatArray, t: YawTransform?, hw: Float, hy: Float,
        lo: FloatArray, span: FloatArray, out: ByteArray, at: Int, p: FloatArray,
    ): Int {
        var o = at
        position(ply, row, t, p)
        for (a in 0..2) {
            val q = ((p[a] - lo[a]) / span[a] * 65535f).roundToInt().coerceIn(0, 65535)
            out[o++] = q.toByte(); out[o++] = (q shr 8).toByte()
        }
        for (a in 0..2) {
            val f = (row[ply.isc[a]] - PackedSplats.LOG_MIN) / (PackedSplats.LOG_MAX - PackedSplats.LOG_MIN)
            out[o++] = (f * 255f).roundToInt().coerceIn(0, 255).toByte()
        }
        val qw = row[ply.irot[0]]; val qx = row[ply.irot[1]]; val qy = row[ply.irot[2]]; val qz = row[ply.irot[3]]
        // (hw, 0, hy, 0) ⊗ q
        var w = hw * qw - hy * qy
        var x = hw * qx + hy * qz
        var y = hw * qy + hy * qw
        var z = hw * qz - hy * qx
        val l = sqrt(w * w + x * x + y * y + z * z).takeIf { it > 0f } ?: 1f
        val sign = if (w < 0f) -1f else 1f // q and −q are the same rotation
        w = w / l * sign; x = x / l * sign; y = y / l * sign; z = z / l * sign
        for (v in floatArrayOf(w, x, y, z)) out[o++] = (v * 127f).roundToInt().coerceIn(-127, 127).toByte()
        for (c in 0..2) out[o++] = ((0.5f + SH_C0 * row[ply.idc[c]]) * 255f).roundToInt().coerceIn(0, 255).toByte()
        out[o++] = (255f / (1f + exp(-row[ply.iop]))).roundToInt().coerceIn(0, 255).toByte()
        return o
    }
}
