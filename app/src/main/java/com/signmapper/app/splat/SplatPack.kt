package com.signmapper.app.splat

import kotlin.math.exp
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
    fun pack(bytes: ByteArray, inside: ((Float, Float, Float) -> Boolean)? = null): PackedSplats {
        val ply = Ply(bytes)
        val row = FloatArray(ply.stride)
        val keep = BooleanArray(ply.n)
        val lo = FloatArray(3) { Float.MAX_VALUE }
        val hi = FloatArray(3) { -Float.MAX_VALUE }
        var n = 0
        for (i in 0 until ply.n) {
            if (ply.opacityLogit(i) < MIN_LOGIT) continue
            ply.row(i, row)
            val x = row[ply.ix]; val y = row[ply.iy]; val z = row[ply.iz]
            if (inside != null && !inside(x, y, z)) continue
            keep[i] = true
            n++
            lo[0] = min(lo[0], x); lo[1] = min(lo[1], y); lo[2] = min(lo[2], z)
            hi[0] = max(hi[0], x); hi[1] = max(hi[1], y); hi[2] = max(hi[2], z)
        }
        if (n == 0) for (a in 0..2) { lo[a] = 0f; hi[a] = 1f }
        val span = FloatArray(3) { max(hi[it] - lo[it], 1e-3f) }
        val out = ByteArray(n * PackedSplats.BYTES)
        var o = 0
        for (i in 0 until ply.n) {
            if (!keep[i]) continue
            ply.row(i, row)
            for (a in 0..2) {
                val v = row[if (a == 0) ply.ix else if (a == 1) ply.iy else ply.iz]
                val q = ((v - lo[a]) / span[a] * 65535f).roundToInt().coerceIn(0, 65535)
                out[o++] = q.toByte(); out[o++] = (q shr 8).toByte()
            }
            for (a in 0..2) {
                val t = (row[ply.isc[a]] - PackedSplats.LOG_MIN) / (PackedSplats.LOG_MAX - PackedSplats.LOG_MIN)
                out[o++] = (t * 255f).roundToInt().coerceIn(0, 255).toByte()
            }
            var w = row[ply.irot[0]]; var x = row[ply.irot[1]]; var y = row[ply.irot[2]]; var z = row[ply.irot[3]]
            val l = sqrt(w * w + x * x + y * y + z * z).takeIf { it > 0f } ?: 1f
            val sign = if (w < 0f) -1f else 1f // q and −q are the same rotation
            w = w / l * sign; x = x / l * sign; y = y / l * sign; z = z / l * sign
            for (v in floatArrayOf(w, x, y, z)) out[o++] = (v * 127f).roundToInt().coerceIn(-127, 127).toByte()
            for (c in 0..2) out[o++] = ((0.5f + SH_C0 * row[ply.idc[c]]) * 255f).roundToInt().coerceIn(0, 255).toByte()
            out[o++] = (255f / (1f + exp(-row[ply.iop]))).roundToInt().coerceIn(0, 255).toByte()
        }
        return PackedSplats(n, lo, span, out)
    }
}
