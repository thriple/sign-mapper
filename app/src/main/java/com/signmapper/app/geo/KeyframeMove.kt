package com.signmapper.app.geo

import com.signmapper.app.export.KeyframeInfo
import kotlin.math.hypot

/**
 * How keyframes moved between two solutions of the camera path (before and after photo alignment),
 * applied to everything else recorded along it: something seen at time t moves the way the
 * keyframes before and after it moved, blended by time. All six directions, unlike [Drift].
 */
class KeyframeMove(times: List<Float>, from: List<FloatArray>, to: List<FloatArray>) {
    private val order = times.indices.sortedBy { times[it] }
    private val times = FloatArray(order.size) { times[order[it]] }
    private val from = order.map { from[it] }
    private val to = order.map { to[it] }

    /** Typical (median) distance the keyframes moved, metres. */
    val medianMove: Float = this.times.indices.map { i -> val a = this.from[i]; val b = this.to[i]; hypot(hypot(a[0] - b[0], a[1] - b[1]), a[2] - b[2]) }.sorted().let { if (it.isEmpty()) 0f else it[it.size / 2] }

    /** A pose (tx, ty, tz, qx, qy, qz, qw) recorded at [t] seconds, moved; unknown times (t < 0) stay. */
    fun pose(pose: FloatArray, t: Float): FloatArray {
        if (t < 0f || times.isEmpty()) return pose
        val (i, w) = at(t)
        val a = Stills.moved(pose, from[i], to[i])
        if (w == 0f) return a
        val b = Stills.moved(pose, from[i + 1], to[i + 1])
        val sign = if ((3..6).sumOf { (a[it] * b[it]).toDouble() } < 0) -1f else 1f
        val out = FloatArray(7) { a[it] * (1 - w) + b[it] * w * (if (it < 3) 1f else sign) }
        val len = kotlin.math.sqrt((3..6).sumOf { (out[it] * out[it]).toDouble() }).toFloat()
        for (k in 3..6) out[k] /= len
        return out
    }

    /** Moves the points [xyz] (x, y, z…), recorded at [t] seconds each, in place. */
    fun points(xyz: FloatArray, t: FloatArray) {
        // Each keyframe's move as one matrix (12 numbers, row by row), so many points go quickly.
        val m = times.indices.map { i -> matrix(from[i], to[i]) }
        if (m.isEmpty()) return
        for (p in t.indices) {
            if (t[p] < 0f) continue
            val (i, w) = at(t[p])
            val a = m[i]; val b = m[if (w == 0f) i else i + 1]
            val x = xyz[p * 3]; val y = xyz[p * 3 + 1]; val z = xyz[p * 3 + 2]
            for (r in 0..2) {
                val k = r * 4
                val va = a[k] * x + a[k + 1] * y + a[k + 2] * z + a[k + 3]
                val vb = b[k] * x + b[k + 1] * y + b[k + 2] * z + b[k + 3]
                xyz[p * 3 + r] = va * (1 - w) + vb * w
            }
        }
    }

    private fun matrix(from: FloatArray, to: FloatArray): FloatArray {
        fun moved(x: Float, y: Float, z: Float) = Stills.moved(floatArrayOf(x, y, z, 0f, 0f, 0f, 1f), from, to)
        val o = moved(0f, 0f, 0f); val x = moved(1f, 0f, 0f); val y = moved(0f, 1f, 0f); val z = moved(0f, 0f, 1f)
        return FloatArray(12) { k -> val r = k / 4; when (k % 4) { 0 -> x[r] - o[r]; 1 -> y[r] - o[r]; 2 -> z[r] - o[r]; else -> o[r] } }
    }

    /** The keyframe at or before [t] and how far towards the next one [t] is (0 at the ends). */
    private fun at(t: Float): Pair<Int, Float> {
        if (t <= times[0]) return 0 to 0f
        if (t >= times.last()) return times.size - 1 to 0f
        var lo = 0; var hi = times.size - 1
        while (hi - lo > 1) { val mid = (lo + hi) / 2; if (times[mid] <= t) lo = mid else hi = mid }
        return lo to (t - times[lo]) / (times[hi] - times[lo]).coerceAtLeast(1e-6f)
    }

    companion object {
        /**
         * The keyframes' move since the points were last placed, for a scan with [clockStartNs]. Where
         * the points' own camera path had each keyframe follows from the depth frames, which always
         * move together with the points: [rawFrames] to [frames] (pose, seconds) is that path's
         * correction, applied to the keyframes' recorded poses [raw]. So this also works for scans whose
         * photos were aligned by an older build, and finds nothing left to do when run again.
         */
        fun since(
            rawFrames: List<Pair<FloatArray, Float>>, frames: List<Pair<FloatArray, Float>>,
            raw: List<KeyframeInfo>, now: List<KeyframeInfo>, clockStartNs: Long,
        ): KeyframeMove? {
            if (clockStartNs == 0L || rawFrames.size != frames.size || frames.size < 3) return null
            val path = KeyframeMove(rawFrames.map { it.second }, rawFrames.map { it.first }, frames.map { it.first })
            val byFile = raw.associateBy { it.file }
            val pairs = now.mapNotNull { k -> byFile[k.file]?.let { it to k } }.filter { it.first.timestampNs >= clockStartNs }
            if (pairs.size < 3) return null
            val t = pairs.map { (it.first.timestampNs - clockStartNs) / 1e9f }
            return KeyframeMove(t, pairs.mapIndexed { i, p -> path.pose(p.first.pose, t[i]) }, pairs.map { it.second.pose })
        }
    }
}
