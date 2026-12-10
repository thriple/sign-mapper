package com.signmapper.app.ar

import android.media.Image
import com.google.ar.core.Camera
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.min
import kotlin.math.sqrt

/**
 * A keyframe grabbed from the camera, in sensor orientation, plus where the camera was. The image is
 * kept as raw plane copies (fast to take on the render thread); [toNv21] does the rest off it.
 */
class CapturedKeyframe(
    private val y: ByteArray,          // width * height, tightly packed
    private val u: ByteArray,          // raw U plane bytes
    private val v: ByteArray,          // raw V plane bytes
    private val uvRowStride: Int,
    private val uvPixelStride: Int,
    val width: Int,
    val height: Int,
    val pose: FloatArray,       // camera.pose: tx, ty, tz, qx, qy, qz, qw (sensor orientation)
    val intrinsics: FloatArray, // fx, fy, cx, cy in pixels of this image
    val timestampNs: Long,
    val sharpness: Float,
) {
    /** NV21 (Y, then interleaved V/U) for JPEG encoding. Call off the render thread. */
    fun toNv21(): ByteArray {
        val out = ByteArray(width * height * 3 / 2)
        y.copyInto(out, 0, 0, width * height)
        var pos = width * height
        for (row in 0 until height / 2) {
            val base = row * uvRowStride
            for (col in 0 until width / 2) {
                val i = base + col * uvPixelStride
                out[pos++] = v[i]
                out[pos++] = u[i]
            }
        }
        return out
    }
}

/**
 * Picks sharp, well-spaced keyframes for splat training (SPLAT_PLAN.md). Runs on the render thread.
 * In each half-second window it keeps the sharpest frame it was shown; at the end of the window that
 * frame is kept if it is at least half as sharp as recent windows (median) and the phone has moved
 * 10 cm or turned 10 degrees since the last keyframe.
 */
class KeyframeRecorder(private val onKeyframe: (CapturedKeyframe) -> Unit) {
    private var windowStart = 0L
    private var best: CapturedKeyframe? = null
    private val recent = ArrayDeque<Float>()
    private var lastPose: FloatArray? = null

    fun consider(image: Image, camera: Camera, timestampNs: Long) {
        if (windowStart == 0L) windowStart = timestampNs
        val score = sharpness(image)
        val floor = median() * 0.5f
        val b = best
        if (score >= floor && (b == null || score > b.sharpness)) best = grab(image, camera, timestampNs, score)
        if (timestampNs - windowStart >= WINDOW_NS) {
            finishWindow(score)
            windowStart = timestampNs
        }
    }

    private fun finishWindow(lastScore: Float) {
        val b = best
        best = null
        recent.addLast(b?.sharpness ?: lastScore)
        while (recent.size > 20) recent.removeFirst()
        if (b == null || b.sharpness < median() * 0.5f) return
        val last = lastPose
        if (last != null && !movedEnough(last, b.pose)) return
        lastPose = b.pose
        onKeyframe(b)
    }

    private fun median(): Float {
        if (recent.isEmpty()) return 0f
        val s = recent.sorted()
        return s[s.size / 2]
    }

    companion object {
        private const val WINDOW_NS = 500_000_000L
        private const val MIN_MOVE_M = 0.10f
        private const val MIN_TURN_RAD = 0.1745f // 10 degrees

        fun movedEnough(a: FloatArray, b: FloatArray): Boolean {
            val dx = a[0] - b[0]; val dy = a[1] - b[1]; val dz = a[2] - b[2]
            if (sqrt(dx * dx + dy * dy + dz * dz) >= MIN_MOVE_M) return true
            val dot = abs(a[3] * b[3] + a[4] * b[4] + a[5] * b[5] + a[6] * b[6])
            return 2f * acos(min(1f, dot)) >= MIN_TURN_RAD
        }

        /**
         * Mean squared Laplacian of brightness on a sparse grid (every 12th pixel, neighbours 4 px away,
         * central 80% of the image; about 10k samples, cheap enough for the render thread).
         * Higher is sharper; only comparable between frames of one scan.
         */
        fun sharpness(image: Image): Float {
            val p = image.planes[0]
            val buf = p.buffer
            val rs = p.rowStride
            val ps = p.pixelStride
            val w = image.width
            val h = image.height
            fun y(x: Int, yy: Int) = (buf.get(yy * rs + x * ps).toInt() and 0xFF)
            var sum = 0.0
            var n = 0
            var yy = h / 10
            while (yy < h - h / 10) {
                var x = w / 10
                while (x < w - w / 10) {
                    val lap = 4 * y(x, yy) - y(x - 4, yy) - y(x + 4, yy) - y(x, yy - 4) - y(x, yy + 4)
                    sum += lap.toDouble() * lap
                    n++
                    x += 12
                }
                yy += 12
            }
            return if (n == 0) 0f else (sum / n).toFloat()
        }

        private fun grab(image: Image, camera: Camera, timestampNs: Long, score: Float): CapturedKeyframe {
            val pose = camera.pose
            val q = pose.rotationQuaternion
            val intr = camera.imageIntrinsics
            val dims = intr.imageDimensions
            val sx = image.width.toFloat() / dims[0]
            val sy = image.height.toFloat() / dims[1]
            // Bulk copies only (a few ms): Y rows without padding, U and V planes as they are.
            val w = image.width
            val h = image.height
            val yP = image.planes[0]
            val y = ByteArray(w * h)
            val rows = yP.buffer.duplicate()
            if (yP.pixelStride == 1) {
                for (row in 0 until h) {
                    rows.position(row * yP.rowStride)
                    rows.get(y, row * w, w)
                }
            } else {
                for (row in 0 until h) for (col in 0 until w) y[row * w + col] = rows.get(row * yP.rowStride + col * yP.pixelStride)
            }
            fun plane(i: Int) = image.planes[i].buffer.duplicate().let { b -> b.rewind(); ByteArray(b.remaining()).also { b.get(it) } }
            return CapturedKeyframe(
                y, plane(1), plane(2), image.planes[1].rowStride, image.planes[1].pixelStride, w, h,
                floatArrayOf(pose.tx(), pose.ty(), pose.tz(), q[0], q[1], q[2], q[3]),
                floatArrayOf(intr.focalLength[0] * sx, intr.focalLength[1] * sy, intr.principalPoint[0] * sx, intr.principalPoint[1] * sy),
                timestampNs, score,
            )
        }
    }
}
