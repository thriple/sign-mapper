package com.signmapper.app.geo

import com.signmapper.app.export.KeyframeInfo
import java.io.File
import kotlin.math.abs

/**
 * Full-size stills (12 MP, taken with the "12 MP stills" toggle) for training splats on the desktop.
 * They are saved like keyframes (stills/st_NNNN.jpg, stills.json, raw ARCore poses) but nothing
 * refines them directly: [follow] moves each the way refining and edge alignment moved the keyframe
 * nearest to it in time. Pure Kotlin, no Android.
 */
object Stills {

    /** The scan's stills that exist, posed to match the refined keyframes. */
    fun read(dir: File): List<KeyframeInfo> {
        val stills = ScanRefine.readKeyframes(File(dir, "stills.json")).filter { File(dir, it.file).exists() }
        if (stills.isEmpty()) return stills
        return follow(stills, ScanRefine.readKeyframes(File(dir, "keyframes.raw.json")), ScanRefine.readKeyframes(File(dir, "keyframes.json")))
    }

    /**
     * Each still moved by (refined pose) x (raw pose)^-1 of the keyframe nearest in time ([raw] and
     * [refined] matched by file). Unchanged when there is nothing to match.
     */
    fun follow(stills: List<KeyframeInfo>, raw: List<KeyframeInfo>, refined: List<KeyframeInfo>): List<KeyframeInfo> {
        val byFile = refined.associateBy { it.file }
        val pairs = raw.mapNotNull { r -> byFile[r.file]?.let { r to it } }.sortedBy { it.first.timestampNs }
        if (pairs.isEmpty()) return stills
        return stills.map { s ->
            val (r, f) = pairs.minBy { abs(it.first.timestampNs - s.timestampNs) }
            KeyframeInfo(s.file, moved(s.pose, r.pose, f.pose), s.intrinsics, s.width, s.height, s.timestampNs, s.sharpness, s.exposure)
        }
    }

    /** [pose] moved by the change from [from] to [to] (all tx, ty, tz, qx, qy, qz, qw). */
    fun moved(pose: FloatArray, from: FloatArray, to: FloatArray): FloatArray {
        // c = to * from^-1
        val qc = qmul(q(to), conj(q(from)))
        val tc = sub(t(to), rotate(qc, t(from)))
        val qs = norm(qmul(qc, q(pose)))
        val ts = add(rotate(qc, t(pose)), tc)
        return floatArrayOf(ts[0].toFloat(), ts[1].toFloat(), ts[2].toFloat(), qs[0].toFloat(), qs[1].toFloat(), qs[2].toFloat(), qs[3].toFloat())
    }

    private fun q(p: FloatArray) = doubleArrayOf(p[3].toDouble(), p[4].toDouble(), p[5].toDouble(), p[6].toDouble())
    private fun t(p: FloatArray) = doubleArrayOf(p[0].toDouble(), p[1].toDouble(), p[2].toDouble())
    private fun conj(a: DoubleArray) = doubleArrayOf(-a[0], -a[1], -a[2], a[3])
    private fun add(a: DoubleArray, b: DoubleArray) = DoubleArray(3) { a[it] + b[it] }
    private fun sub(a: DoubleArray, b: DoubleArray) = DoubleArray(3) { a[it] - b[it] }
    private fun norm(a: DoubleArray): DoubleArray {
        val n = kotlin.math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2] + a[3] * a[3])
        return DoubleArray(4) { a[it] / n }
    }

    /** Hamilton product of (x, y, z, w) quaternions. */
    private fun qmul(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
        a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
        a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
        a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
        a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2],
    )

    private fun rotate(q: DoubleArray, v: DoubleArray): DoubleArray {
        val r = qmul(qmul(q, doubleArrayOf(v[0], v[1], v[2], 0.0)), conj(q))
        return doubleArrayOf(r[0], r[1], r[2])
    }

    /**
     * Intrinsics (fx, fy, cx, cy) of a [w2] x [h2] picture from the same sensor as a [w1] x [h1] one
     * with intrinsics [k]: both are taken as centred crops of the sensor, scaled to fill the
     * narrower side (a 16:9 1920 x 1080 frame is the full width of a 4:3 4080 x 3072 one).
     */
    fun scaleIntrinsics(k: FloatArray, w1: Int, h1: Int, w2: Int, h2: Int): FloatArray {
        val s = if (w1.toFloat() / h1 >= w2.toFloat() / h2) w2.toFloat() / w1 else h2.toFloat() / h1
        return floatArrayOf(k[0] * s, k[1] * s, (k[2] - w1 / 2f) * s + w2 / 2f, (k[3] - h1 / 2f) * s + h2 / 2f)
    }
}
