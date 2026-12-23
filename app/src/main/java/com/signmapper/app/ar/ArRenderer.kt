package com.signmapper.app.ar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.core.content.ContextCompat
import com.google.ar.core.AugmentedImage
import com.google.ar.core.Camera
import com.google.ar.core.Coordinates2d
import com.google.ar.core.DepthPoint
import com.google.ar.core.Frame
import com.google.ar.core.ImageMetadata
import com.google.ar.core.Plane
import com.google.ar.core.Point
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.signmapper.app.geo.DepthImage
import com.signmapper.app.geo.FlatPlane
import com.signmapper.app.geo.PlaneFill
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Reads the camera colour at world points for one frame. The CPU image, [Camera.getPose] and
 * image intrinsics all share the sensor's orientation (camera looks along -Z, +Y up).
 */
private class ColorSampler(val image: Image, camera: Camera) : AutoCloseable {
    private val toCamera = camera.pose.inverse()
    private val w = image.width
    private val h = image.height
    private val fx: Float
    private val fy: Float
    private val cx: Float
    private val cy: Float
    private val yP = image.planes[0]
    private val uP = image.planes[1]
    private val vP = image.planes[2]
    private val world = FloatArray(3)
    private val local = FloatArray(3)

    init {
        val intr = camera.imageIntrinsics
        val dims = intr.imageDimensions
        val sx = w.toFloat() / dims[0]
        val sy = h.toFloat() / dims[1]
        fx = intr.focalLength[0] * sx; fy = intr.focalLength[1] * sy
        cx = intr.principalPoint[0] * sx; cy = intr.principalPoint[1] * sy
    }

    /** Opaque colour, or 0 when the point is outside this frame. */
    fun colorAt(x: Float, y: Float, z: Float): Int {
        world[0] = x; world[1] = y; world[2] = z
        toCamera.transformPoint(world, 0, local, 0)
        val d = -local[2]
        if (d < 0.1f) return 0
        val px = (fx * local[0] / d + cx).toInt()
        val py = (cy - fy * local[1] / d).toInt()
        if (px < 0 || py < 0 || px >= w || py >= h) return 0
        val yy = (yP.buffer.get(py * yP.rowStride + px * yP.pixelStride).toInt() and 0xFF).toFloat()
        val u = (uP.buffer.get((py / 2) * uP.rowStride + (px / 2) * uP.pixelStride).toInt() and 0xFF) - 128f
        val v = (vP.buffer.get((py / 2) * vP.rowStride + (px / 2) * vP.pixelStride).toInt() and 0xFF) - 128f
        val r = (yy + 1.402f * v).toInt().coerceIn(0, 255)
        val g = (yy - 0.344f * u - 0.714f * v).toInt().coerceIn(0, 255)
        val b = (yy + 1.772f * u).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    /** Colour where the camera ray (x, y, -1) lands in this image (camera space), or 0 if outside. */
    fun colorAtRay(x: Float, y: Float): Int {
        val px = (fx * x + cx).toInt()
        val py = (cy - fy * y).toInt()
        if (px < 0 || py < 0 || px >= w || py >= h) return 0
        val yy = (yP.buffer.get(py * yP.rowStride + px * yP.pixelStride).toInt() and 0xFF).toFloat()
        val u = (uP.buffer.get((py / 2) * uP.rowStride + (px / 2) * uP.pixelStride).toInt() and 0xFF) - 128f
        val v = (vP.buffer.get((py / 2) * vP.rowStride + (px / 2) * vP.pixelStride).toInt() and 0xFF) - 128f
        val r = (yy + 1.402f * v).toInt().coerceIn(0, 255)
        val g = (yy - 0.344f * u - 0.714f * v).toInt().coerceIn(0, 255)
        val b = (yy + 1.772f * u).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    override fun close() = image.close()
}

/** A frame grabbed by the shutter: NV21 bytes plus where the camera was. */
class CapturedFrame(
    val nv21: ByteArray,
    val width: Int,
    val height: Int,
    val pose: FloatArray,       // display-oriented camera pose: tx, ty, tz, qx, qy, qz, qw
    val intrinsics: FloatArray, // fx, fy, cx, cy, width, height of the sensor image
    val rotation: Int,          // degrees to turn the image upright
)

/**
 * Draws the camera feed, the collected points and the pins, and does the work that must
 * happen on the render thread: collecting points, the crosshair hit-test and grabbing frames.
 */
class ArRenderer(
    private val context: Context,
    private val live: LiveScan,
    private val onPinPlaced: (x: Float, y: Float, z: Float) -> Unit,
    private val onCaptured: (CapturedFrame) -> Unit,
    private val onMessage: (String) -> Unit,
    private val onMarker: (number: Int, pose: FloatArray, scale: Float) -> Unit,
) : GLSurfaceView.Renderer {

    private val main = Handler(Looper.getMainLooper())
    private val power = context.getSystemService(android.os.PowerManager::class.java)

    private var cameraTex = 0
    private var textureSession: Session? = null
    private var bgProgram = 0
    private var ptProgram = 0
    private var cloudVbo = 0
    private var cloudUploaded = -1
    private var cloudCount = 0
    // The cloud's vertex data is copied out on a worker thread (it grows to a few MB on long
    // scans); the render thread only hands the ready buffer to the GPU. One copy in flight at most.
    private val cloudReady = java.util.concurrent.atomic.AtomicReference<CloudCopy?>(null)
    @Volatile private var cloudBusy = false
    private var cloudSpare: FloatBuffer? = null
    private var cloudColorSpare: ByteBuffer? = null
    private val depthPending = java.util.concurrent.atomic.AtomicInteger(0)
    private var lastDepthT = -1f // depth worker only
    private var cloudColorVbo = 0
    private var cloudProgram = 0
    private class CloudCopy(val buf: FloatBuffer, val floats: Int, val version: Int, val colors: ByteBuffer, val kept: Int)
    private var viewW = 1
    private var viewH = 1
    private var geometryDirty = true
    private var uvReady = false
    private var frameNo = 0L
    private var lastStatus = ""
    private val markerReported = HashMap<Int, Long>()
    private val markerHinted = HashMap<Int, Long>()
    private val keyframes = KeyframeRecorder(if (live.scan.closeUp) 0.04f else 0.10f) { k -> main.post { live.addKeyframe(k) } }
    private var turningTooFast = false
    private var coolRequested = false
    private var slowWindows = 0

    private val ndc: FloatBuffer = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val uv: FloatBuffer = floatBuffer(FloatArray(8))
    private val pinBuf: FloatBuffer = floatBuffer(FloatArray(3))
    private val proj = FloatArray(16)
    private val view = FloatArray(16)
    private val vp = FloatArray(16)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        cameraTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        bgProgram = program(BG_VS, BG_FS)
        ptProgram = program(PT_VS, PT_FS)
        cloudProgram = program(CLOUD_VS, CLOUD_FS)
        val b = IntArray(2)
        GLES20.glGenBuffers(2, b, 0)
        cloudVbo = b[0]
        cloudColorVbo = b[1]
        cloudUploaded = -1
        textureSession = null
        uvReady = false
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        viewW = width
        viewH = height
        geometryDirty = true
    }

    /**
     * 12 MP stills: tells [StillCamera] this frame's camera timestamp, pose and predicted smear
     * (turn rate x exposure x focal length, in px of a 1920-wide picture as for keyframes).
     */
    private fun offerStill(frame: Frame, camera: Camera, stills: StillCamera) {
        val intr = camera.imageIntrinsics
        val dims = intr.imageDimensions
        val k = stills.intrinsics ?: com.signmapper.app.geo.Stills.scaleIntrinsics(
            floatArrayOf(intr.focalLength[0], intr.focalLength[1], intr.principalPoint[0], intr.principalPoint[1]),
            dims[0], dims[1], stills.size.width, stills.size.height,
        ).also { stills.intrinsics = it }
        val exposure = try {
            frame.imageMetadata.getLong(ImageMetadata.SENSOR_EXPOSURE_TIME)
        } catch (e: Exception) { KeyframeRecorder.DEFAULT_EXPOSURE_NS }
        val blurPx = keyframes.turnRate * (exposure / 1e9f) * k[0] * 1920f / stills.size.width
        val pose = camera.pose
        val q = pose.rotationQuaternion
        stills.frame(frame.androidCameraTimestamp, floatArrayOf(pose.tx(), pose.ty(), pose.tz(), q[0], q[1], q[2], q[3]), blurPx, KeyframeRecorder.light(frame))
    }

    private fun displayRotation(): Int = ContextCompat.getDisplayOrDefault(context).rotation

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val session = live.session ?: return
        if (textureSession !== session) {
            session.setCameraTextureName(cameraTex)
            textureSession = session
            geometryDirty = true
        }
        if (geometryDirty) {
            session.setDisplayGeometry(displayRotation(), viewW, viewH)
            geometryDirty = false
        }
        val updateStart = System.nanoTime()
        val frame = try {
            session.update()
        } catch (e: Exception) {
            return // paused, or the camera is busy for a moment
        }
        if (frame.hasDisplayGeometryChanged() || !uvReady) {
            ndc.position(0); uv.position(0)
            frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, ndc, Coordinates2d.TEXTURE_NORMALIZED, uv)
            uvReady = true
        }
        if (frame.timestamp == 0L) return
        val workStart = System.nanoTime()
        drawBackground()

        val camera = frame.camera
        reportTracking(camera)
        if (camera.trackingState != TrackingState.TRACKING) return
        live.tick(frame.timestamp)
        if (!live.recording) return // camera only until the user taps Start
        frameNo++
        keyframes.track(camera, frame.timestamp)
        live.stillCamera?.let { stills -> offerStill(frame, camera, stills) }
        // Work below is counted in frames at 30 fps; at 60 fps every other frame is enough.
        val k = if (live.fps >= 60) 2L else 1L

        // Every 3rd frame, colour new and old points from the camera image (averaged over time).
        val sampler = if (frameNo % (3 * k) == 0L) {
            try { ColorSampler(frame.acquireCameraImage(), camera) } catch (e: Exception) { null }
        } else null
        live.points.beginFrame() // sightings are counted once per frame
        try {
            if (frameNo % k == 0L) collectFeaturePoints(frame, sampler)
            if (depthDue(camera, frame.timestamp)) {
                val t0 = System.nanoTime()
                collectDepth(frame, camera, sampler, emptyList()) // plane fill off: it added false surfaces (DECISIONS.md)
                live.perf.part(PerfLog.DEPTH, System.nanoTime() - t0)
            }
            // Keyframe candidates 5 times a second keep the render thread light.
            if (sampler != null && frameNo % (6 * k) == 0L && live.keyframeCount < MAX_KEYFRAMES) {
                val exposure = try {
                    frame.imageMetadata.getLong(ImageMetadata.SENSOR_EXPOSURE_TIME)
                } catch (e: Exception) { KeyframeRecorder.DEFAULT_EXPOSURE_NS }
                val t0 = System.nanoTime()
                keyframes.consider(frame, sampler.image, camera, frame.timestamp, exposure)
                live.perf.part(PerfLog.KEYFRAME, System.nanoTime() - t0)
                // "Turn slower" only when turning has smeared every frame for a second: a sharp one in
                // a brief pause is enough for a keyframe, so normal quick moves don't set it off.
                val fast = keyframes.blurSkipAtNs != 0L && frame.timestamp - keyframes.blurSkipAtNs < 700_000_000L &&
                    frame.timestamp - keyframes.sharpAtNs > 1_000_000_000L
                if (fast != turningTooFast) {
                    turningTooFast = fast
                    main.post { live.turnSlower = fast }
                }
            }
        } finally {
            sampler?.close() // before capture(), which needs the camera image too
        }
        trackMarkers(frame)
        if (live.wantPin) {
            live.wantPin = false
            dropPin(frame)
        }
        if (live.wantPhoto) {
            live.wantPhoto = false
            capture(frame, camera)
        }

        camera.getProjectionMatrix(proj, 0, 0.05f, 100f)
        camera.getViewMatrix(view, 0)
        android.opengl.Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
        drawCloud()
        drawPins()
        if (frameNo % (3 * (if (live.fps >= 60) 2L else 1L)) == 0L) publishPinScreens()
        val end = System.nanoTime()
        if (live.perf.frame(workStart - updateStart, end - workStart, frame.timestamp)) {
            val markers = session.getAllTrackables(AugmentedImage::class.java)
                .count { it.trackingState == TrackingState.TRACKING && it.trackingMethod == AugmentedImage.TrackingMethod.FULL_TRACKING }
            live.perf.flush(live.now(), power, markers, cloudCount, live.keyframeCount, live.fps,
                live.stillCamera?.saved ?: -1, live.stillCamera?.unmatched ?: -1)
            // Getting hot: drop to 30 fps for the rest of the scan (each frame then costs the camera,
            // ARCore and the app about half as much). 0.85: scan 16 already slowed down at 0.87.
            // Also when the camera has been getting under 70% of its frames for 10 s: the phone is
            // already slowing down (scan 16 dropped to ~32 of 60 at a forecast of only 0.87).
            slowWindows = if (live.perf.cameraFps < 0.7f * live.fps) slowWindows + 1 else 0
            val hot = live.perf.headroom >= HOT_HEADROOM || live.perf.thermal >= android.os.PowerManager.THERMAL_STATUS_MODERATE ||
                slowWindows >= 2
            if (hot && live.fps >= 60 && !coolRequested) {
                coolRequested = true
                main.post { live.coolDown()?.let(onMessage) }
            }
        }
    }

    // ----- drawing -----

    private fun drawBackground() {
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthMask(false)
        GLES20.glUseProgram(bgProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(bgProgram, "u_Tex"), 0)
        val aPos = GLES20.glGetAttribLocation(bgProgram, "a_Position")
        val aUv = GLES20.glGetAttribLocation(bgProgram, "a_TexCoord")
        ndc.position(0); uv.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, ndc)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 0, uv)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
        GLES20.glDepthMask(true)
    }

    private fun drawCloud() {
        val acc = live.points
        // Redone every 1/3 s, less often as the cloud grows (each copy and upload costs more): up to
        // about once a second at 300k+ points, so long scans don't stutter more and more.
        val every = 10L * (if (live.fps >= 60) 2L else 1L) * (1 + cloudCount / 150_000)
        if (acc.version + live.confidence.version != cloudUploaded && !cloudBusy && frameNo % every == 0L) {
            cloudBusy = true
            val spare = cloudSpare
            cloudSpare = null
            val spareColors = cloudColorSpare
            cloudColorSpare = null
            cloudWorker.execute {
                try {
                    val version = acc.version + live.confidence.version
                    // The kept points, then preview-only points from unsure depth (red/orange, never
                    // saved), so a blank wall shows as red instead of staying empty.
                    val kept = acc.snapshot()
                    val (previewXyz, previewArgb) = live.confidence.preview()
                    val snap = kept + previewXyz
                    // Reuse the last buffer when it's big enough (direct buffers are slow to make and free).
                    val buf = spare?.takeIf { it.capacity() >= snap.size }
                        ?: ByteBuffer.allocateDirect(snap.size * 5 + 4096).order(ByteOrder.nativeOrder()).asFloatBuffer()
                    buf.clear(); buf.put(snap); buf.position(0)
                    // Heatmap: each point coloured by how sure the depth around it is (RGBA bytes).
                    val argb = live.confidence.colors(kept, kept.size / 3) + previewArgb
                    val col = spareColors?.takeIf { it.capacity() >= argb.size * 4 }?.also { it.clear() }
                        ?: ByteBuffer.allocateDirect(argb.size * 5 + 4096).order(ByteOrder.nativeOrder())
                    for (c in argb) { col.put((c shr 16).toByte()); col.put((c shr 8).toByte()); col.put(c.toByte()); col.put((c ushr 24).toByte()) }
                    col.position(0)
                    cloudReady.set(CloudCopy(buf, snap.size, version, col, kept.size / 3))
                } finally {
                    cloudBusy = false
                }
            }
        }
        cloudReady.getAndSet(null)?.let { c ->
            val t0 = System.nanoTime()
            cloudCount = c.floats / 3
            cloudUploaded = c.version
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, cloudVbo)
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, c.floats * 4, c.buf, GLES20.GL_DYNAMIC_DRAW)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, cloudColorVbo)
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, c.floats / 3 * 4, c.colors, GLES20.GL_DYNAMIC_DRAW)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
            cloudSpare = c.buf
            cloudColorSpare = c.colors
            live.perf.part(PerfLog.CLOUD, System.nanoTime() - t0)
            val n = c.kept // points kept (preview ones are only drawn)
            main.post { live.pointCount = n }
        }
        if (cloudCount == 0) return
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(cloudProgram)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(cloudProgram, "u_MVP"), 1, false, vp, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(cloudProgram, "u_Size"), 6f)
        val aPos = GLES20.glGetAttribLocation(cloudProgram, "a_Position")
        val aCol = GLES20.glGetAttribLocation(cloudProgram, "a_Color")
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, cloudVbo)
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, 0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, cloudColorVbo)
        GLES20.glVertexAttribPointer(aCol, 4, GLES20.GL_UNSIGNED_BYTE, true, 0, 0)
        GLES20.glEnableVertexAttribArray(aCol)
        GLES20.glDrawArrays(GLES20.GL_POINTS, 0, cloudCount)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aCol)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun drawPins() {
        val pins = live.pinsForGl
        val photos = live.photosForGl
        if (pins.isEmpty() && photos.isEmpty() && live.markersForGl.isEmpty()) return
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(ptProgram)
        val aPos = GLES20.glGetAttribLocation(ptProgram, "a_Position")
        GLES20.glEnableVertexAttribArray(aPos)
        fun dot(x: Float, y: Float, z: Float, color: Int, size: Float) {
            pinBuf.position(0)
            pinBuf.put(x); pinBuf.put(y); pinBuf.put(z)
            pinBuf.position(0)
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, pinBuf)
            setPointUniforms(color, size)
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, 1)
        }
        val density = context.resources.displayMetrics.density
        for (m in live.markersForGl) {
            dot(m.pose[0], m.pose[1], m.pose[2], Color.BLACK, 30f * density)
            dot(m.pose[0], m.pose[1], m.pose[2], MARKER_COLOR, 24f * density)
        }
        for (p in photos) {
            dot(p.pose[0], p.pose[1], p.pose[2], Color.BLACK, 22f * density)
            dot(p.pose[0], p.pose[1], p.pose[2], Color.WHITE, 16f * density)
        }
        for (p in pins) {
            dot(p.x, p.y, p.z, Color.WHITE, 26f * density)
            dot(p.x, p.y, p.z, p.color, 19f * density)
        }
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun setPointUniforms(color: Int, size: Float) {
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(ptProgram, "u_MVP"), 1, false, vp, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(ptProgram, "u_Size"), size)
        GLES20.glUniform4f(
            GLES20.glGetUniformLocation(ptProgram, "u_Color"),
            Color.red(color) / 255f, Color.green(color) / 255f, Color.blue(color) / 255f, Color.alpha(color) / 255f,
        )
    }

    /** Where each pin is on screen, for the text labels drawn over the AR view. */
    private fun publishPinScreens() {
        val out = HashMap<String, Offset>()
        val v = FloatArray(4)
        val r = FloatArray(4)
        fun put(key: String, x: Float, y: Float, z: Float) {
            v[0] = x; v[1] = y; v[2] = z; v[3] = 1f
            android.opengl.Matrix.multiplyMV(r, 0, vp, 0, v, 0)
            if (r[3] <= 0f) return
            out[key] = Offset((r[0] / r[3] + 1f) / 2f * viewW, (1f - r[1] / r[3]) / 2f * viewH)
        }
        for (p in live.pinsForGl) put(p.id, p.x, p.y, p.z)
        for (m in live.markersForGl) put("marker:${m.number}", m.pose[0], m.pose[1], m.pose[2])
        for (ph in live.photosForGl) put("photo:${ph.photoId}", ph.pose[0], ph.pose[1], ph.pose[2])
        // Warning triangles: the 10 nearest in view.
        val warn = live.confidence.warnings()
        val inView = ArrayList<Pair<Float, Offset>>()
        for (i in 0 until warn.size / 3) {
            v[0] = warn[i * 3]; v[1] = warn[i * 3 + 1]; v[2] = warn[i * 3 + 2]; v[3] = 1f
            android.opengl.Matrix.multiplyMV(r, 0, vp, 0, v, 0)
            if (r[3] <= 0.1f) continue
            val sx = r[0] / r[3]; val sy = r[1] / r[3]
            if (sx < -1f || sx > 1f || sy < -1f || sy > 1f) continue
            inView += r[3] to Offset((sx + 1f) / 2f * viewW, (1f - sy) / 2f * viewH)
        }
        // Nearest first, and none within ~60 dp of one already placed: a blank wall gives one or two
        // triangles, not a swarm of neighbouring cells.
        val minGap = 60f * context.resources.displayMetrics.density
        val tri = ArrayList<Offset>()
        for ((_, o) in inView.sortedBy { it.first }) {
            if (tri.size >= 10) break
            if (tri.none { (it - o).getDistance() < minGap }) tri += o
        }
        val done = live.confidence.justCleared(live.now())
        val pops = ArrayList<Pair<Offset, Float>>()
        for (i in 0 until done.size / 4) {
            v[0] = done[i * 4]; v[1] = done[i * 4 + 1]; v[2] = done[i * 4 + 2]; v[3] = 1f
            android.opengl.Matrix.multiplyMV(r, 0, vp, 0, v, 0)
            if (r[3] <= 0.1f) continue
            pops += Offset((r[0] / r[3] + 1f) / 2f * viewW, (1f - r[1] / r[3]) / 2f * viewH) to (done[i * 4 + 3] / com.signmapper.app.geo.ConfidenceGrid.POP_S).coerceIn(0f, 1f)
        }
        main.post { live.pinScreen = out; live.warnScreen = tri; live.clearedScreen = pops }
    }

    // ----- tracking, points, pins, photos -----

    private fun reportTracking(camera: Camera) {
        val tracking = camera.trackingState == TrackingState.TRACKING
        val msg = when {
            tracking -> if (live.fps >= 60) "Tracking · 60 fps" else if (live.cooled) "Tracking · 30 fps (phone warm)" else "Tracking"
            camera.trackingState == TrackingState.STOPPED -> "Tracking stopped"
            else -> when (camera.trackingFailureReason) {
                TrackingFailureReason.INSUFFICIENT_LIGHT -> "Too dark"
                TrackingFailureReason.EXCESSIVE_MOTION -> "Moving too fast"
                TrackingFailureReason.INSUFFICIENT_FEATURES -> "Aim at a spot with more detail"
                TrackingFailureReason.CAMERA_UNAVAILABLE -> "Camera busy"
                else -> "Move the phone slowly to start"
            }
        }
        if (msg != lastStatus) {
            lastStatus = msg
            main.post {
                live.status = msg
                live.tracking = tracking
            }
        }
    }

    /**
     * Reports fully tracked printed markers, at most twice a second each, and only good views:
     * within 10 marker widths (about 1.9 m for the big ones, 1 m for the small) and no more than
     * 50° off head-on, where ARCore's reading of a marker is steadiest. Also passes ARCore's own
     * estimate of the printed width as a fraction of the expected one (print-size check).
     */
    private fun trackMarkers(frame: Frame) {
        val now = System.currentTimeMillis()
        val cam = frame.camera.pose
        for (img in frame.getUpdatedTrackables(AugmentedImage::class.java)) {
            if (img.trackingState != TrackingState.TRACKING) continue
            if (img.trackingMethod != AugmentedImage.TrackingMethod.FULL_TRACKING) continue
            val n = markerNumber(img.name) ?: continue
            if (now - (markerReported[n] ?: 0L) < 500) continue
            val p = img.centerPose
            val dx = cam.tx() - p.tx(); val dy = cam.ty() - p.ty(); val dz = cam.tz() - p.tz()
            val dist = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
            val normal = p.yAxis // out of the printed image
            val facing = kotlin.math.abs(normal[0] * dx + normal[1] * dy + normal[2] * dz) / dist
            val width = markerWidth(n)
            if (dist > 10f * width || facing < 0.64f) { // cos 50°
                // Seen, but not well enough to trust: say why (every 3 s at most), so holding still
                // at a bad spot doesn't look like the app ignoring the marker.
                if (now - (markerHinted[n] ?: 0L) > 3000) {
                    markerHinted[n] = now
                    val hint = if (dist > 10f * width) "Marker $n: move closer (within ${"%.1f".format(10f * width)} m)" else "Marker $n: face it more squarely"
                    main.post { onMessage(hint) }
                }
                continue
            }
            markerReported[n] = now
            val q = p.rotationQuaternion
            val pose = floatArrayOf(p.tx(), p.ty(), p.tz(), q[0], q[1], q[2], q[3])
            val scale = img.extentX / width
            main.post { onMarker(n, pose, scale) }
        }
    }

    private fun collectFeaturePoints(frame: Frame, sampler: ColorSampler?) {
        val now = live.now()
        val cloud = frame.acquirePointCloud()
        try {
            val b = cloud.points
            while (b.remaining() >= 4) {
                val x = b.get(); val y = b.get(); val z = b.get(); val c = b.get()
                if (c >= 0.3f) live.points.add(x, y, z, sampler?.colorAt(x, y, z) ?: 0, now)
            }
        } finally {
            cloud.close()
        }
    }

    /** Back-projects confident raw depth samples into world points (denser walls than feature points). */
    /** ARCore's current floors, walls and ceilings, for filling blank stretches the depth misses. */
    private fun flatPlanes(session: Session): List<FlatPlane> = try {
        session.getAllTrackables(Plane::class.java)
            .filter { it.trackingState == TrackingState.TRACKING && it.subsumedBy == null }
            .map { p ->
                val c = p.centerPose
                val poly = p.polygon
                FlatPlane(c.translation, c.xAxis, c.yAxis, c.zAxis, FloatArray(poly.remaining()).also { poly.get(it) })
            }
    } catch (e: Exception) { emptyList() }

    private var depthAtNs = 0L
    private var depthPose: FloatArray? = null

    /**
     * Whether to take a depth frame now: every half second, or every quarter second once the phone
     * has moved 15 cm or turned 10° since the last one, so quick moves still overlap for the refine.
     */
    private fun depthDue(camera: Camera, ts: Long): Boolean {
        val dt = ts - depthAtNs
        if (dt < 250_000_000L) return false
        val p = camera.pose
        val now = floatArrayOf(p.tx(), p.ty(), p.tz(), p.qx(), p.qy(), p.qz(), p.qw())
        val last = depthPose
        val due = dt >= 500_000_000L || last == null || run {
            val dx = now[0] - last[0]; val dy = now[1] - last[1]; val dz = now[2] - last[2]
            val dot = kotlin.math.abs(now[3] * last[3] + now[4] * last[4] + now[5] * last[5] + now[6] * last[6]).coerceAtMost(1f)
            kotlin.math.sqrt(dx * dx + dy * dy + dz * dz) >= 0.15f || 2f * kotlin.math.acos(dot) >= 0.1745f
        }
        if (due) { depthAtNs = ts; depthPose = now }
        return due
    }

    private fun collectDepth(frame: Frame, camera: Camera, sampler: ColorSampler?, planes: List<FlatPlane>) {
        val now = live.now()
        val maxMm = if (live.scan.outdoor) DepthImage.OUTDOOR_MM else if (live.scan.closeUp) DepthImage.CLOSE_MM else DepthImage.INDOOR_MM
        val depth: Image
        val conf: Image
        try {
            depth = frame.acquireRawDepthImage16Bits()
        } catch (e: Exception) {
            return // depth off or not ready yet
        }
        try {
            conf = frame.acquireRawDepthConfidenceImage()
        } catch (e: Exception) {
            depth.close()
            return
        }
        try {
            // Every depth frame is also kept for depth fusion (TSDF) when the scan is finished.
            val pose = camera.pose
            val q = pose.rotationQuaternion
            val img = KeyframeRecorder.copyDepth(depth, conf, camera)
            live.addDepthFrame(floatArrayOf(pose.tx(), pose.ty(), pose.tz(), q[0], q[1], q[2], q[3]), now, img)
            // Turning it into points took 30-120 ms on the render thread (perf.csv, scan 15), so that
            // runs on a worker. Only the colours are read here, while the camera image is open: the
            // image pixel a depth pixel lands on doesn't depend on how far away it is.
            if (depthPending.get() >= 2) return // the worker is behind: skip (the frame is still kept for fusion)
            val colors = sampler?.let { sm ->
                IntArray(((img.height + 1) / 2) * ((img.width + 1) / 2)) { i ->
                    val u = (i % ((img.width + 1) / 2)) * 2
                    val v = (i / ((img.width + 1) / 2)) * 2
                    sm.colorAtRay((u - img.cx) / img.fx, (img.cy - v) / img.fy)
                }
            }
            depthPending.incrementAndGet()
            depthWorker.execute {
                try {
                    depthToPoints(img, pose, colors, planes, maxMm, now)
                } catch (e: Exception) {
                    // a bad frame only loses its points
                } finally {
                    depthPending.decrementAndGet()
                }
            }
        } finally {
            depth.close()
            conf.close()
        }
    }

    /** Back-projects confident depth samples (every 2nd pixel) into world points; worker thread. */
    private fun depthToPoints(img: DepthImage, pose: Pose, colors: IntArray?, planes: List<FlatPlane>, maxMm: Int, now: Float) {
        val dw = img.width
        val dh = img.height
        val cw = (dw + 1) / 2
        val local = FloatArray(3)
        val world = FloatArray(3)
        val eye = pose.translation
        val ray = FloatArray(3)
        fun mmAt(uu: Int, vv: Int): Int =
            if (uu < 0 || vv < 0 || uu >= dw || vv >= dh) 0 else img.mm[vv * dw + uu].toInt() and 0xFFFF
        // Samples on an edge between near and far are smeared between the two ("flying pixels"),
        // which shows as streaks along the line of sight. Skip any that jump > 8% from a neighbour.
        fun onEdge(u: Int, v: Int, mm: Int): Boolean {
            val limit = mm * 8 / 100
            val a = mmAt(u - 2, v); val b = mmAt(u + 2, v); val c = mmAt(u, v - 2); val d = mmAt(u, v + 2)
            return (a != 0 && kotlin.math.abs(a - mm) > limit) || (b != 0 && kotlin.math.abs(b - mm) > limit) ||
                (c != 0 && kotlin.math.abs(c - mm) > limit) || (d != 0 && kotlin.math.abs(d - mm) > limit)
        }
        var v = 0
        while (v < dh) {
            var u = 0
            while (u < dw) {
                val mm = mmAt(u, v)
                val cf = img.conf[v * dw + u].toInt() and 0xFF
                val color = colors?.get((v / 2) * cw + u / 2) ?: 0
                val inRange = mm in 200..maxMm && !onEdge(u, v, mm)
                if (inRange) {
                    val d = mm / 1000f
                    // Image pixel to camera space (OpenGL camera: +Y up, looking along -Z).
                    local[0] = d * (u - img.cx) / img.fx
                    local[1] = d * (img.cy - v) / img.fy
                    local[2] = -d
                    pose.transformPoint(local, 0, world, 0)
                    // Every sample counts towards how sure its area is; only sure ones become points.
                    live.confidence.add(world[0], world[1], world[2], cf >= 200, d, now)
                    if (cf >= 200) live.points.add(world[0], world[1], world[2], color, now)
                }
                if (planes.isNotEmpty() && colors != null && (mm == 0 || cf < 200)) {
                    // No sure depth here (blank wall, ceiling, floor): if the pixel looks onto one of
                    // ARCore's planes, put a point where it lands. Skipped when even the unsure depth
                    // disagrees with the plane by more than 15 cm either way: something stands in
                    // front of it (furniture, a person), or the plane runs on past its real edge.
                    local[0] = (u - img.cx) / img.fx; local[1] = (img.cy - v) / img.fy; local[2] = -1f
                    val len = kotlin.math.sqrt(local[0] * local[0] + local[1] * local[1] + 1f)
                    local[0] /= len; local[1] /= len; local[2] /= len
                    pose.rotateVector(local, 0, ray, 0)
                    val t = PlaneFill.hit(eye, ray, planes)
                    val depthAlongRay = mm / 1000f * len
                    if (t > 0f && (mm == 0 || kotlin.math.abs(depthAlongRay - t) < 0.15f)) {
                        world[0] = eye[0] + ray[0] * t; world[1] = eye[1] + ray[1] * t; world[2] = eye[2] + ray[2] * t
                        if (color != 0) live.points.add(world[0], world[1], world[2], color, now)
                    }
                }
                u += 2
            }
            v += 2
        }
        live.confidence.endFrame(now, if (lastDepthT < 0f) 0f else (now - lastDepthT).coerceIn(0f, 1f))
        lastDepthT = now
    }

    private fun dropPin(frame: Frame) {
        val hits = frame.hitTest(viewW / 2f, viewH / 2f)
        val hit = hits.firstOrNull { h ->
            val t = h.trackable
            (t is Plane && t.isPoseInPolygon(h.hitPose)) || t is DepthPoint
        } ?: hits.firstOrNull { it.trackable is Point }
        if (hit == null) {
            main.post { onMessage("No surface under the crosshair. Move a little, or aim at a spot with more detail.") }
            return
        }
        val p = hit.hitPose
        val x = p.tx(); val y = p.ty(); val z = p.tz()
        main.post { onPinPlaced(x, y, z) }
    }

    private fun capture(frame: Frame, camera: Camera) {
        val image = try {
            frame.acquireCameraImage()
        } catch (e: NotYetAvailableException) {
            main.post { onMessage("The camera image isn't ready. Try again.") }
            return
        }
        val nv21: ByteArray
        val w: Int
        val h: Int
        try {
            w = image.width
            h = image.height
            nv21 = yuvToNv21(image)
        } finally {
            image.close()
        }
        val pose = camera.displayOrientedPose
        val q = pose.rotationQuaternion
        val intr = camera.imageIntrinsics
        val f = intr.focalLength
        val c = intr.principalPoint
        val dims = intr.imageDimensions
        val rotation = (live.sensorOrientation - displayRotation() * 90 + 360) % 360
        val shot = CapturedFrame(
            nv21, w, h,
            floatArrayOf(pose.tx(), pose.ty(), pose.tz(), q[0], q[1], q[2], q[3]),
            floatArrayOf(f[0], f[1], c[0], c[1], dims[0].toFloat(), dims[1].toFloat()),
            rotation,
        )
        main.post { onCaptured(shot) }
    }

    companion object {
        /** Orange, for printed markers (pins use the user's colours, photos white). */
        val MARKER_COLOR = 0xFFFF9100.toInt()

        /** Keyframes per scan, for splat training (about 120-240 MB at most). */
        const val MAX_KEYFRAMES = 400

        private const val BG_VS = """
            attribute vec4 a_Position;
            attribute vec2 a_TexCoord;
            varying vec2 v_TexCoord;
            void main() { gl_Position = a_Position; v_TexCoord = a_TexCoord; }
        """
        private const val BG_FS = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 v_TexCoord;
            uniform samplerExternalOES u_Tex;
            void main() { gl_FragColor = texture2D(u_Tex, v_TexCoord); }
        """
        private const val PT_VS = """
            uniform mat4 u_MVP;
            uniform float u_Size;
            attribute vec4 a_Position;
            void main() { gl_Position = u_MVP * vec4(a_Position.xyz, 1.0); gl_PointSize = u_Size; }
        """
        /** The scan's points, each with its own colour (confidence heatmap), slightly see-through. */
        private const val CLOUD_VS = """
            uniform mat4 u_MVP;
            uniform float u_Size;
            attribute vec4 a_Position;
            attribute vec4 a_Color;
            varying vec4 v_Color;
            void main() { gl_Position = u_MVP * vec4(a_Position.xyz, 1.0); gl_PointSize = u_Size; v_Color = a_Color; }
        """
        private const val CLOUD_FS = """
            precision mediump float;
            varying vec4 v_Color;
            void main() {
                vec2 c = gl_PointCoord - vec2(0.5);
                if (dot(c, c) > 0.25) discard;
                gl_FragColor = vec4(v_Color.rgb, 0.6);
            }
        """
        private const val PT_FS = """
            precision mediump float;
            uniform vec4 u_Color;
            void main() {
                vec2 c = gl_PointCoord - vec2(0.5);
                if (dot(c, c) > 0.25) discard;
                gl_FragColor = u_Color;
            }
        """

        private fun shader(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src.trimIndent())
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) error("Shader error: " + GLES20.glGetShaderInfoLog(s))
            return s
        }

        private fun program(vs: String, fs: String): Int {
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(p)
            return p
        }

        /** Android's 10 s heat forecast at which recording drops to 30 fps (1.0 = the phone slows itself). */
        private const val HOT_HEADROOM = 0.85f

        /** Shared by every scan screen, so no thread is left behind when one closes. */
        private val depthWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "depth-points").apply { isDaemon = true } }
        private val cloudWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "cloud-copy").apply { isDaemon = true } }

        private fun floatBuffer(a: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(a); position(0)
            }

        /** YUV_420_888 to NV21 (Y plane, then interleaved V/U), handling row and pixel strides. */
        fun yuvToNv21(image: Image): ByteArray {
            val w = image.width
            val h = image.height
            val out = ByteArray(w * h * 3 / 2)
            val yP = image.planes[0]
            val uP = image.planes[1]
            val vP = image.planes[2]
            val yb = yP.buffer
            var pos = 0
            if (yP.pixelStride == 1) {
                // Fast path: whole rows at once.
                val rows = yb.duplicate()
                for (row in 0 until h) {
                    rows.position(row * yP.rowStride)
                    rows.get(out, pos, w)
                    pos += w
                }
            } else {
                for (row in 0 until h) {
                    val base = row * yP.rowStride
                    for (col in 0 until w) out[pos++] = yb.get(base + col * yP.pixelStride)
                }
            }
            val ub = uP.buffer
            val vb = vP.buffer
            for (row in 0 until h / 2) {
                for (col in 0 until w / 2) {
                    out[pos++] = vb.get(row * vP.rowStride + col * vP.pixelStride)
                    out[pos++] = ub.get(row * uP.rowStride + col * uP.pixelStride)
                }
            }
            return out
        }

        /** Turns a captured frame into an upright bitmap. Call off the main thread. */
        fun toBitmap(shot: CapturedFrame): Bitmap {
            val jpeg = ByteArrayOutputStream()
            YuvImage(shot.nv21, ImageFormat.NV21, shot.width, shot.height, null)
                .compressToJpeg(Rect(0, 0, shot.width, shot.height), 95, jpeg)
            val bytes = jpeg.toByteArray()
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (shot.rotation == 0) return bmp
            val m = Matrix().apply { postRotate(shot.rotation.toFloat()) }
            val upright = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (upright !== bmp) bmp.recycle()
            return upright
        }
    }
}
