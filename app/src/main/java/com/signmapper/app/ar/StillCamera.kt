package com.signmapper.app.ar

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import com.google.ar.core.Session
import com.signmapper.app.export.KeyframeInfo
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The "12 MP stills" toggle (DECISIONS.md 2026-12-16): ARCore runs in shared-camera mode and this
 * opens the camera itself, adding a full-size JPEG output. The camera then sends a JPEG with every
 * frame (ARCore adds the output to its own repeating request); every [WINDOW_NS] the one taken while
 * the phone turned least is kept, if the phone moved since the last. Its pose is ARCore's for the
 * frame with the same camera timestamp. Saved raw, like keyframes; geo/Stills.kt makes them follow
 * the refined keyframes, and Memap Desktop trains on them.
 */
class StillCamera(
    activity: Activity,
    private val session: Session,
    /** Called on the camera thread with a still to save: its info, JPEG bytes and their length. */
    private val onStill: (KeyframeInfo, ByteArray, Int) -> Unit,
) {
    private val manager = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraId = session.cameraConfig.cameraId
    private val thread = HandlerThread("stills").apply { start() }
    private val handler = Handler(thread.looper)

    /** The camera's largest JPEG size (4080 x 3072 on a Pixel 6 Pro). */
    val size: Size = manager.getCameraCharacteristics(cameraId).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        ?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width * it.height } ?: Size(1920, 1080)

    @Volatile private var device: CameraDevice? = null
    @Volatile private var capture: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    @Volatile private var opening = false
    /** False after [closeCamera]: a camera that finishes opening after the scan paused is closed again. */
    @Volatile private var wanted = false
    /** False once the camera refused the JPEG output: the scan then carries on without stills. */
    @Volatile var enabled = true
        private set

    // ----- counters for perf.csv (read on the render thread) -----
    @Volatile var saved = 0
        private set
    /** JPEGs whose frame the render thread never saw (no pose), so they couldn't be used. */
    @Volatile var unmatched = 0
        private set

    // ----- render thread → camera thread -----
    private class Seen(val ns: Long, val pose: FloatArray, val blurPx: Float, val exposure: Float)
    private val seen = ArrayDeque<Seen>()
    /** fx, fy, cx, cy for the JPEG size, from ARCore's CPU image intrinsics (geo/Stills.scaleIntrinsics). */
    @Volatile var intrinsics: FloatArray? = null

    /**
     * Render thread: a tracked frame's camera timestamp, pose, predicted smear in px at 1920 wide, and
     * light gathered (KeyframeRecorder.light; the JPEG comes from the same capture).
     */
    fun frame(androidNs: Long, pose: FloatArray, blurPx: Float, exposure: Float) {
        synchronized(seen) {
            seen.addLast(Seen(androidNs, pose, blurPx, exposure))
            while (seen.size > 90) seen.removeFirst()
        }
    }

    // ----- camera thread: picking -----
    private var windowStart = 0L
    private var best: ByteArray? = null
    private var bestLength = 0
    private var bestSeen: Seen? = null
    private var lastPose: FloatArray? = null

    private fun onJpeg(r: ImageReader) {
        val img = r.acquireLatestImage() ?: return
        img.use {
            val ns = it.timestamp
            val f = synchronized(seen) { seen.lastOrNull { s -> abs(s.ns - ns) < 1_000_000L } }
            if (f == null) { unmatched++; return }
            if (windowStart == 0L) windowStart = ns
            if (ns - windowStart >= WINDOW_NS) {
                finishWindow()
                windowStart = ns
            }
            if (saved >= MAX_STILLS || f.blurPx > KeyframeRecorder.MAX_BLUR_PX) return
            val b = bestSeen
            if (b != null && f.blurPx >= b.blurPx) return
            val buf = it.planes[0].buffer
            val n = buf.remaining()
            val dst = best?.takeIf { a -> a.size >= n } ?: ByteArray(n + n / 4)
            buf.get(dst, 0, n)
            best = dst; bestLength = n; bestSeen = f
        }
    }

    private fun finishWindow() {
        val f = bestSeen ?: return
        val bytes = best ?: return
        bestSeen = null
        best = null // handed on: the next window gets a fresh buffer
        val k = intrinsics ?: return
        val last = lastPose
        if (last != null && !moved(last, f.pose)) return
        lastPose = f.pose
        val file = String.format(java.util.Locale.US, "stills/st_%04d.jpg", saved++)
        onStill(KeyframeInfo(file, f.pose, k, size.width, size.height, f.ns, 1f / (1f + f.blurPx), f.exposure), bytes, bestLength)
    }

    /** 5 cm or 5 degrees since the last still. */
    private fun moved(a: FloatArray, b: FloatArray): Boolean {
        val dx = a[0] - b[0]; val dy = a[1] - b[1]; val dz = a[2] - b[2]
        if (sqrt(dx * dx + dy * dy + dz * dz) >= 0.05f) return true
        return KeyframeRecorder.angle(a.copyOfRange(3, 7), b.copyOfRange(3, 7)) >= Math.toRadians(5.0)
    }

    // ----- camera -----

    /**
     * Opens the camera with ARCore's outputs plus the JPEG output, then resumes ARCore. [done] gets
     * null when running, or a message (on the camera thread). If the camera refuses the JPEG output,
     * it opens again without it and the scan goes on without stills.
     */
    @SuppressLint("MissingPermission") // the scan's camera permission is asked before the scanner opens
    fun open(done: (String?) -> Unit) {
        wanted = true
        if (opening || device != null) return
        opening = true
        retryOpen = null
        try {
            val shared = session.sharedCamera
            val r = if (enabled) {
                reader ?: ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).also {
                    it.setOnImageAvailableListener({ rd -> onJpeg(rd) }, handler)
                    reader = it
                }
            } else null
            shared.setAppSurfaces(cameraId, listOfNotNull(r?.surface))
            manager.openCamera(cameraId, shared.createARDeviceStateCallback(object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    if (!wanted) { opening = false; closeCamera(); return }
                    val ar = shared.arCoreSurfaces
                    val builder = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    for (sf in ar) builder.addTarget(sf)
                    builder.set(CaptureRequest.JPEG_QUALITY, 88.toByte())
                    @Suppress("DEPRECATION")
                    d.createCaptureSession(ar + listOfNotNull(r?.surface), shared.createARSessionStateCallback(object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(cs: CameraCaptureSession) {
                            capture = cs
                            opening = false
                            if (!wanted) { closeCamera(); return }
                            try {
                                cs.setRepeatingRequest(builder.build(), null, handler)
                                session.resume()
                                tries = 0
                                done(null)
                            } catch (e: Exception) {
                                done("Couldn't start the camera: ${e.message ?: e.javaClass.simpleName}")
                            }
                        }

                        override fun onConfigureFailed(cs: CameraCaptureSession) {
                            opening = false
                            val still = wanted
                            closeCamera()
                            if (enabled) {
                                enabled = false
                                done("This camera mode can't take 12 MP stills: scanning without them")
                                if (still) open(done)
                            } else {
                                done("Couldn't start the camera")
                            }
                        }
                    }, handler), handler)
                }

                override fun onDisconnected(d: CameraDevice) { opening = false; d.close(); if (device === d) device = null }
                override fun onError(d: CameraDevice, error: Int) {
                    opening = false
                    val still = wanted
                    runCatching { d.close() }
                    closeCamera()
                    if (enabled && error == CameraDevice.StateCallback.ERROR_CAMERA_DEVICE) {
                        // The camera gave up with the JPEG output: carry on scanning without stills.
                        enabled = false
                        runCatching { session.pause() }
                        done("The camera couldn't keep up with 12 MP stills (error $error): scanning without them")
                        // The camera service restarts after a device error: give it a moment.
                        if (still) later(done)
                    } else {
                        done("Camera error $error")
                    }
                }
            }, handler), handler)
        } catch (e: Exception) {
            opening = false
            // Right after a camera error the camera service may still be restarting ("unknown device"):
            // try again a few times before giving up.
            if (tries < MAX_TRIES) {
                done("Waiting for the camera…")
                later(done)
            } else {
                done("Couldn't open the camera: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private var tries = 0
    private var retryOpen: Runnable? = null

    /** Opens again in a second (camera thread), unless the scan paused meanwhile. */
    private fun later(done: (String?) -> Unit) {
        tries++
        retryOpen?.let { handler.removeCallbacks(it) }
        val r = Runnable { if (wanted) open(done) }
        retryOpen = r
        handler.postDelayed(r, 1_000L)
    }

    /** Call after pausing ARCore. */
    fun closeCamera() {
        wanted = false
        runCatching { capture?.close() }
        runCatching { device?.close() }
        capture = null; device = null
    }

    /** Ends for good: keeps the last window's still, then closes everything. Call after ARCore is closed. */
    fun release() {
        handler.post {
            finishWindow()
            closeCamera()
            runCatching { reader?.close() }
            reader = null
            thread.quitSafely()
        }
    }

    companion object {
        /** One still per 2 s at most (~2.5 MB each). */
        private const val WINDOW_NS = 2_000_000_000L
        /** Tries to open the camera after an error, a second apart. */
        private const val MAX_TRIES = 5
        /** About 20 minutes of stills (~1.5 GB). */
        private const val MAX_STILLS = 600
    }
}
