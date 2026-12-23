package com.signmapper.app.ar

import android.media.Image
import com.google.ar.core.Camera
import com.google.ar.core.Frame
import com.google.ar.core.ImageMetadata
import com.signmapper.app.geo.DepthImage
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.asin

/**
 * A keyframe grabbed from the camera, in sensor orientation, plus where the camera was. The image is
 * kept as raw plane copies (fast to take on the render thread); [toNv21] does the rest off it.
 */
class CapturedKeyframe(
    internal val y: ByteArray,         // width * height, tightly packed
    internal val u: ByteArray,         // raw U plane bytes
    internal val v: ByteArray,         // raw V plane bytes
    private val uvRowStride: Int,
    private val uvPixelStride: Int,
    val width: Int,
    val height: Int,
    val pose: FloatArray,       // camera.pose: tx, ty, tz, qx, qy, qz, qw (sensor orientation)
    val intrinsics: FloatArray, // fx, fy, cx, cy in pixels of this image
    val timestampNs: Long,
    val sharpness: Float,
    /** ARCore's raw depth for this frame (for cleaning points, geo/PointClean.kt), if it had any. */
    val depth: DepthImage? = null,
    /** Light gathered (see [KeyframeRecorder.light]); 0 when the camera didn't say. */
    val exposure: Float = 0f,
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
 * [minMoveM] (10 cm; close-up scans 4 cm) or turned 10 degrees since the last keyframe. Frames the motion says will be smeared (turn rate
 * from ARCore's gyro-fused pose x exposure x focal length > [MAX_BLUR_PX]) are skipped before scoring.
 */
class KeyframeRecorder(private val minMoveM: Float, private val onKeyframe: (CapturedKeyframe) -> Unit) {
    private var windowStart = 0L
    private var best: CapturedKeyframe? = null
    private val recent = ArrayDeque<Float>()
    private var lastPose: FloatArray? = null
    private var prevQ: FloatArray? = null
    private var prevT = 0L
    /** rad/s, from the last two tracked frames. */
    var turnRate = 0f
        private set
    /** Time of the last candidate skipped because turning would smear it (0 = never). */
    var blurSkipAtNs = 0L
        private set
    /** Time of the last candidate sharp enough to keep (0 = none yet). */
    var sharpAtNs = 0L
        private set

    /** Call on every tracked frame so the turn rate is current. */
    fun track(camera: Camera, timestampNs: Long) {
        val q = camera.pose.rotationQuaternion
        val p = prevQ
        if (p != null && timestampNs > prevT) turnRate = (angle(p, q) / ((timestampNs - prevT) / 1e9)).toFloat()
        prevQ = q
        prevT = timestampNs
    }

    /** [exposureNs]: the frame's exposure time. */
    fun consider(frame: Frame, image: Image, camera: Camera, timestampNs: Long, exposureNs: Long) {
        if (windowStart == 0L) windowStart = timestampNs
        val blurPx = turnRate * (exposureNs / 1e9f) * camera.imageIntrinsics.focalLength[0] * image.width / camera.imageIntrinsics.imageDimensions[0]
        var score: Float? = null
        if (blurPx > MAX_BLUR_PX) blurSkipAtNs = timestampNs
        if (blurPx <= MAX_BLUR_PX) {
            sharpAtNs = timestampNs
            val s = sharpness(image)
            score = s
            val b = best
            if (s >= median() * 0.5f && (b == null || s > b.sharpness)) best = grab(frame, image, camera, timestampNs, s, b)
        }
        if (timestampNs - windowStart >= WINDOW_NS) {
            finishWindow(score)
            windowStart = timestampNs
        }
    }

    private fun finishWindow(lastScore: Float?) {
        val b = best
        best = null
        (b?.sharpness ?: lastScore)?.let { recent.addLast(it) }
        while (recent.size > 20) recent.removeFirst()
        if (b == null || b.sharpness < median() * 0.5f) return
        val last = lastPose
        if (last != null && !movedEnough(last, b.pose, minMoveM)) return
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
        private const val MIN_TURN_RAD = 0.1745f // 10 degrees
        const val MAX_BLUR_PX = 6f // predicted smear from turning; about 3 px at half resolution
        const val DEFAULT_EXPOSURE_NS = 16_666_667L // 1/60 s, if the camera doesn't report it

        /**
         * Light the frame gathered: exposure time in seconds × ISO / 100, so the splat trainer can
         * even out brightness between photos (DECISIONS.md 2026-12-17). 0 when the camera doesn't say.
         */
        fun light(frame: Frame): Float = try {
            val m = frame.imageMetadata
            val t = m.getLong(ImageMetadata.SENSOR_EXPOSURE_TIME)
            val iso = m.getInt(ImageMetadata.SENSOR_SENSITIVITY)
            if (t > 0 && iso > 0) (t / 1e9 * iso / 100).toFloat() else 0f
        } catch (e: Exception) { 0f }

        /** Angle in radians between two rotations (x, y, z, w quaternions); accurate for small turns. */
        fun angle(a: FloatArray, b: FloatArray): Double {
            val dot = abs(a[0].toDouble() * b[0] + a[1].toDouble() * b[1] + a[2].toDouble() * b[2] + a[3].toDouble() * b[3])
            return 2 * asin(sqrt(maxOf(0.0, 1 - dot * dot)))
        }

        fun movedEnough(a: FloatArray, b: FloatArray, minMoveM: Float): Boolean {
            val dx = a[0] - b[0]; val dy = a[1] - b[1]; val dz = a[2] - b[2]
            if (sqrt(dx * dx + dy * dy + dz * dz) >= minMoveM) return true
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

        /** Copies the frame's raw depth and confidence (about 160 x 90, a few hundred µs), or null. */
        private fun grabDepth(frame: Frame, camera: Camera): DepthImage? = try {
            frame.acquireRawDepthImage16Bits().use { depth ->
                frame.acquireRawDepthConfidenceImage().use { conf -> copyDepth(depth, conf, camera) }
            }
        } catch (e: Exception) {
            null // depth off or not ready
        }

        /** ARCore raw depth and confidence images copied out, with intrinsics for their size. */
        fun copyDepth(depth: Image, conf: Image, camera: Camera): DepthImage {
            val w = depth.width
            val h = depth.height
            val intr = camera.textureIntrinsics
            val dims = intr.imageDimensions
            val dp = depth.planes[0]
            val db = dp.buffer.order(ByteOrder.LITTLE_ENDIAN)
            val cp = conf.planes[0]
            val cb = cp.buffer
            val mm = ShortArray(w * h)
            val cf = ByteArray(w * h)
            for (v in 0 until h) for (u in 0 until w) {
                mm[v * w + u] = db.getShort(v * dp.rowStride + u * dp.pixelStride)
                cf[v * w + u] = cb.get(v * cp.rowStride + u * cp.pixelStride)
            }
            return DepthImage(
                w, h,
                intr.focalLength[0] * w / dims[0], intr.focalLength[1] * h / dims[1],
                intr.principalPoint[0] * w / dims[0], intr.principalPoint[1] * h / dims[1],
                mm, cf,
            )
        }

        /** [old]: the candidate it replaces, not yet handed on; its ~3 MB of buffers are reused (less garbage). */
        private fun grab(frame: Frame, image: Image, camera: Camera, timestampNs: Long, score: Float, old: CapturedKeyframe?): CapturedKeyframe {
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
            val y = old?.y?.takeIf { it.size == w * h } ?: ByteArray(w * h)
            val rows = yP.buffer.duplicate()
            if (yP.pixelStride == 1) {
                for (row in 0 until h) {
                    rows.position(row * yP.rowStride)
                    rows.get(y, row * w, w)
                }
            } else {
                for (row in 0 until h) for (col in 0 until w) y[row * w + col] = rows.get(row * yP.rowStride + col * yP.pixelStride)
            }
            fun plane(i: Int, reuse: ByteArray?) = image.planes[i].buffer.duplicate().let { b ->
                b.rewind()
                (reuse?.takeIf { it.size == b.remaining() } ?: ByteArray(b.remaining())).also { b.get(it) }
            }
            return CapturedKeyframe(
                y, plane(1, old?.u), plane(2, old?.v), image.planes[1].rowStride, image.planes[1].pixelStride, w, h,
                floatArrayOf(pose.tx(), pose.ty(), pose.tz(), q[0], q[1], q[2], q[3]),
                floatArrayOf(intr.focalLength[0] * sx, intr.focalLength[1] * sy, intr.principalPoint[0] * sx, intr.principalPoint[1] * sy),
                timestampNs, score, grabDepth(frame, camera), light(frame),
            )
        }
    }
}
