package com.signmapper.app.ar

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import kotlinx.coroutines.delay
import java.io.File
import java.util.EnumSet
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Camera test (DECISIONS.md 2026-12-16): can the phone take full-size stills (12 MP) for the
 * desktop splats while ARCore keeps tracking and making depth? Lists ARCore's camera choices, then
 * runs ARCore in shared-camera mode with a full-size JPEG output added: 15 s without stills, then
 * 15 s with a still every 2 s, measuring tracking, frame rate, depth and how long stills take.
 * Nothing is saved but the report (camera-test.txt), which the user sends back.
 */
class CameraProbe(private val activity: Activity) {
    var status by mutableStateOf("Starting…")
    var live by mutableStateOf("")
    var report by mutableStateOf<String?>(null)

    private val out = StringBuilder()
    private val thread = HandlerThread("camera-test").apply { start() }
    private val handler = Handler(thread.looper)
    private val manager = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var session: Session? = null
    private var device: CameraDevice? = null
    private var capture: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var arSurfaces: List<android.view.Surface> = emptyList()
    @Volatile private var running = false
    @Volatile private var textureId = -1
    @Volatile private var textureSession: Session? = null
    @Volatile private var failed: String? = null

    // Per phase: frames, tracking frames, largest gap, depth images (new ones) and their filled share.
    private class Phase {
        var frames = 0; var tracking = 0; var maxGapMs = 0L; var lastNs = 0L
        var startMs = 0L; var endMs = 0L
        var depth = 0; var depthFill = 0.0; var lastDepthNs = 0L
    }
    @Volatile private var phase: Phase? = null
    private val stills = ArrayList<String>()
    @Volatile private var stillAskedMs = 0L

    fun line(s: String) { synchronized(out) { out.appendLine(s) } }

    /** ARCore's camera choices in a normal session, and the camera's JPEG sizes. Returns the camera id. */
    fun listConfigs(): String? = try {
        val s = Session(activity)
        line("Memap camera test")
        line("ARCore camera choices (normal session):")
        val filter = CameraConfigFilter(s).setFacingDirection(CameraConfig.FacingDirection.BACK)
            .setTargetFps(EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30, CameraConfig.TargetFps.TARGET_FPS_60))
        for (c in s.getSupportedCameraConfigs(filter)) {
            line("  camera ${c.cameraId}: image ${c.imageSize}, texture ${c.textureSize}, fps ${c.fpsRange}, depth sensor ${c.depthSensorUsage}")
        }
        line("  depth (normal session): ${s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)}")
        val id = s.cameraConfig.cameraId
        s.close()
        val ch = manager.getCameraCharacteristics(id)
        val level = ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        line("Camera $id hardware level $level; largest JPEG sizes: " + jpegSizes(id).take(5).joinToString())
        id
    } catch (e: Exception) {
        line("Couldn't list cameras: $e"); null
    }

    fun jpegSizes(id: String): List<Size> =
        manager.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)?.sortedByDescending { it.width * it.height } ?: emptyList()

    /**
     * Opens ARCore in shared-camera mode with a JPEG output of [size]; calls [done] with true once
     * ARCore runs, false if the camera refused that output (then everything is closed again).
     */
    @SuppressLint("MissingPermission") // the scan's camera permission is asked before this screen opens
    fun open(size: Size, done: (Boolean) -> Unit) {
        try {
            val s = Session(activity, EnumSet.of(Session.Feature.SHARED_CAMERA))
            session = s
            val config = Config(s)
            config.focusMode = Config.FocusMode.FIXED
            config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            config.lightEstimationMode = Config.LightEstimationMode.DISABLED
            val depthOk = s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
            if (depthOk) config.depthMode = Config.DepthMode.AUTOMATIC
            s.configure(config)
            val c = s.cameraConfig
            line("Shared session: camera ${c.cameraId}, image ${c.imageSize}, texture ${c.textureSize}, fps ${c.fpsRange}; depth supported: $depthOk")
            val shared = s.sharedCamera
            val r = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
            reader = r
            r.setOnImageAvailableListener({ rd ->
                rd.acquireLatestImage()?.use { img ->
                    val ms = SystemClock.elapsedRealtime() - stillAskedMs
                    val bytes = img.planes[0].buffer.remaining()
                    synchronized(stills) { stills += "${img.width}x${img.height}, ${bytes / 1024} KB, ready after $ms ms" }
                }
            }, handler)
            shared.setAppSurfaces(c.cameraId, listOf(r.surface))
            manager.openCamera(c.cameraId, shared.createARDeviceStateCallback(object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    arSurfaces = shared.arCoreSurfaces
                    val builder = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    for (sf in arSurfaces) builder.addTarget(sf)
                    @Suppress("DEPRECATION")
                    d.createCaptureSession(arSurfaces + r.surface, shared.createARSessionStateCallback(object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(cs: CameraCaptureSession) {
                            capture = cs
                            try {
                                cs.setRepeatingRequest(builder.build(), null, handler)
                                s.resume()
                                running = true
                                done(true)
                            } catch (e: Exception) {
                                failed = "couldn't start: $e"; done(false)
                            }
                        }
                        override fun onConfigureFailed(cs: CameraCaptureSession) {
                            line("  camera refused JPEG $size alongside ARCore")
                            done(false)
                        }
                    }, handler), handler)
                }
                override fun onDisconnected(d: CameraDevice) { d.close() }
                override fun onError(d: CameraDevice, error: Int) { failed = "camera error $error"; d.close(); done(false) }
            }, handler), handler)
        } catch (e: Exception) {
            line("  shared session failed: $e")
            done(false)
        }
    }

    /** Asks for one still alongside ARCore's own streams. */
    fun takeStill() {
        val d = device ?: return
        val cs = capture ?: return
        val r = reader ?: return
        handler.post {
            try {
                val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                for (sf in arSurfaces) b.addTarget(sf)
                b.addTarget(r.surface)
                b.set(CaptureRequest.JPEG_QUALITY, 90.toByte())
                stillAskedMs = SystemClock.elapsedRealtime()
                cs.capture(b.build(), null, handler)
            } catch (e: Exception) {
                synchronized(stills) { stills += "still failed: $e" }
            }
        }
    }

    /** GL thread: ARCore's update, counted into the current phase. */
    fun onFrame() {
        val s = session ?: return
        if (!running) return
        if (textureSession !== s) {
            if (textureId < 0) return
            s.setCameraTextureName(textureId); textureSession = s
        }
        val frame = try { s.update() } catch (e: Exception) { return }
        val p = phase ?: return
        val ts = frame.timestamp
        if (ts == p.lastNs) return
        if (p.lastNs != 0L) p.maxGapMs = maxOf(p.maxGapMs, (ts - p.lastNs) / 1_000_000)
        p.lastNs = ts
        p.frames++
        if (frame.camera.trackingState == TrackingState.TRACKING) p.tracking++
        try {
            frame.acquireRawDepthImage16Bits().use { img ->
                if (img.timestamp != p.lastDepthNs) {
                    p.lastDepthNs = img.timestamp
                    val buf = img.planes[0].buffer.asShortBuffer()
                    var filled = 0
                    val n = buf.remaining()
                    for (i in 0 until n) if (buf.get(i).toInt() != 0) filled++
                    p.depth++
                    p.depthFill += filled.toDouble() / n
                }
            }
        } catch (_: NotYetAvailableException) {
        } catch (_: Exception) {
        }
        live = "${if (frame.camera.trackingState == TrackingState.TRACKING) "Tracking" else "Not tracking"} · ${p.frames} frames · ${p.depth} depth · ${synchronized(stills) { stills.size }} stills"
    }

    fun setTexture(id: Int) { textureId = id }

    suspend fun runPhase(name: String, seconds: Int, withStills: Boolean) {
        val p = Phase().apply { startMs = SystemClock.elapsedRealtime() }
        phase = p
        status = name
        val before = synchronized(stills) { stills.size }
        var next = 1000L
        while (SystemClock.elapsedRealtime() - p.startMs < seconds * 1000L) {
            delay(100)
            if (withStills && SystemClock.elapsedRealtime() - p.startMs >= next) { takeStill(); next += 2000 }
            failed?.let { line("Stopped: $it"); return }
        }
        p.endMs = SystemClock.elapsedRealtime()
        phase = null
        val secs = (p.endMs - p.startMs) / 1000.0
        line("$name: %.1f fps, tracking %.0f%% of frames, longest gap %d ms, %d depth images (%.1f a second, %.0f%% filled)".format(
            p.frames / secs, if (p.frames > 0) 100.0 * p.tracking / p.frames else 0.0, p.maxGapMs, p.depth, p.depth / secs,
            if (p.depth > 0) 100 * p.depthFill / p.depth else 0.0,
        ))
        if (withStills) synchronized(stills) {
            line("  stills asked: ${seconds / 2}, arrived: ${stills.size - before}")
            for (st in stills.drop(before)) line("  $st")
        }
    }

    fun close() {
        running = false
        runCatching { session?.pause() }
        runCatching { capture?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        runCatching { session?.close() }
        session = null; device = null; capture = null; reader = null
    }

    fun finish(): String {
        close()
        thread.quitSafely()
        val text = synchronized(out) { out.toString() }
        runCatching { File(activity.filesDir, "camera-test.txt").writeText(text) }
        report = text
        return text
    }
}

/** The camera test screen: runs [CameraProbe] once, then shows the report with a Share button. */
@Composable
fun CameraTestScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val activity = context as? Activity ?: return
    val probe = remember { CameraProbe(activity) }
    val glView = remember {
        GLSurfaceView(context).apply {
            setEGLContextClientVersion(2)
            keepScreenOn = true
            setRenderer(object : GLSurfaceView.Renderer {
                override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
                    val t = IntArray(1)
                    GLES20.glGenTextures(1, t, 0)
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0])
                    probe.setTexture(t[0])
                }
                override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) { GLES20.glViewport(0, 0, width, height) }
                override fun onDrawFrame(gl: GL10?) {
                    GLES20.glClearColor(0f, 0f, 0f, 1f)
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                    probe.onFrame()
                }
            })
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
    }
    DisposableEffect(Unit) { onDispose { probe.finish() } }
    LaunchedEffect(Unit) {
        val id = probe.listConfigs()
        if (id == null) { probe.finish(); return@LaunchedEffect }
        // Largest JPEG first; smaller ones if the camera refuses it alongside ARCore.
        var opened = false
        for (size in probe.jpegSizes(id).take(4)) {
            probe.status = "Opening the camera with $size stills…"
            opened = kotlinx.coroutines.suspendCancellableCoroutine { cont -> probe.open(size) { ok -> if (cont.isActive) cont.resumeWith(Result.success(ok)) } }
            if (opened) { probe.line("Running with JPEG $size"); break }
            probe.close()
        }
        if (opened) {
            probe.status = "Getting ready: move the phone slowly"
            delay(3000)
            probe.runPhase("Without stills", 15, withStills = false)
            probe.runPhase("With a still every 2 s", 15, withStills = true)
        }
        probe.finish()
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (probe.report == null) AndroidView({ glView }, Modifier.fillMaxSize())
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Text("Camera test", color = Color.White, style = MaterialTheme.typography.titleLarge)
            val report = probe.report
            if (report == null) {
                Text("Walk slowly round the room, pointing at things, for about 35 seconds.", color = Color.White)
                Spacer(Modifier.height(12.dp))
                Text(probe.status, color = Color.White, style = MaterialTheme.typography.titleMedium)
                Text(probe.live, color = Color.White)
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = onClose) { Text("Stop") }
            } else {
                Text("Done. Send this to Claude.", color = Color.White)
                Spacer(Modifier.height(8.dp))
                Row {
                    Button(onClick = {
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report), "Share report"))
                    }) { Text("Share") }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = onClose) { Text("Close") }
                }
                Spacer(Modifier.height(8.dp))
                Text(report, color = Color.White, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()))
            }
        }
    }
}
