package com.signmapper.app.ar

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import com.google.ar.core.Camera
import com.google.ar.core.Frame
import com.google.ar.core.ImageMetadata
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * MeMapB: records what a home-grown tracker would need, next to ARCore's answer (DECISIONS.md
 * 2026-12-18 "MeMapB tracking log"). In the scan folder's track/:
 * - imu.csv: raw gyro and accelerometer at the fastest rate the phone allows
 *   (t_ns, a|g, x, y, z, then the bias Android estimated for uncalibrated sensors).
 * - cam/<t_ns>.jpg: every camera frame (at most ~30 a second), greyscale, scaled down to about 640 wide.
 * - frames.csv: per frame its timestamps, ARCore's camera pose (physical camera, not display-rotated),
 *   intrinsics for the small image, exposure and tracking state: the teacher to compare against.
 * - depth/<t_ns>.raw.depth and .dense.depth, rgb/<t_ns>.jpg, depth.csv: for training a depth model
 *   with ARCore as the teacher. Each time Memap takes a depth frame (2-4 a second): ARCore's raw depth
 *   with its confidence, ARCore's smoothed full depth (its confidence bytes are the raw one's), and the
 *   camera image in colour at the small size. Files are geo/DepthImage's format (PointClean.kt).
 * - info.json: phone, camera calibration from Android (lens intrinsics, distortion, lens pose),
 *   timestamp source, the sensors used, and counts.
 * Timestamps: frames carry ARCore's frame.timestamp and the camera's own (androidCameraTimestamp);
 * sensor events use elapsedRealtimeNanos, the camera's clock when its timestamp source is REALTIME.
 */
class TrackLog(context: Context, private val dir: File, cameraId: String, private val cpuW: Int, private val cpuH: Int, fps: Int) {
    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val imuThread = HandlerThread("tracklog-imu").apply { start() }
    private val imuHandler = Handler(imuThread.looper)
    private val worker = Executors.newSingleThreadExecutor()
    private val camDir = File(dir, "cam").apply { mkdirs() }
    private val imu: BufferedWriter = File(dir, "imu.csv").bufferedWriter()
    private val frames: BufferedWriter = File(dir, "frames.csv").bufferedWriter()
    private val depthDir = File(dir, "depth").apply { mkdirs() }
    private val rgbDir = File(dir, "rgb").apply { mkdirs() }
    private val depths: BufferedWriter = File(dir, "depth.csv").bufferedWriter()
    @Volatile var depthSaved = 0
        private set

    /** Scale down by a whole number to about 640 wide (1920 -> 640). */
    private val step = maxOf(1, cpuW / 640)
    private val outW = (cpuW / step) and 1.inv()
    private val outH = (cpuH / step) and 1.inv()
    /** Full-size luma copies, handed from the render thread to the worker and back. */
    private val buffers = ArrayBlockingQueue<ByteArray>(POOL).apply { repeat(POOL) { add(ByteArray(cpuW * cpuH)) } }
    private val pending = AtomicInteger(0)
    @Volatile private var closed = false
    private var lastNs = 0L
    @Volatile var saved = 0
        private set
    @Volatile var dropped = 0
        private set

    private val accel = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER_UNCALIBRATED) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyro = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED) ?: sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private var listening = false

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            if (closed) return
            val kind = if (e.sensor.type == Sensor.TYPE_GYROSCOPE || e.sensor.type == Sensor.TYPE_GYROSCOPE_UNCALIBRATED) 'g' else 'a'
            val v = e.values
            val sb = StringBuilder(80).append(e.timestamp).append(',').append(kind)
            for (i in 0 until minOf(v.size, 6)) sb.append(',').append(v[i])
            imu.write(sb.append('\n').toString())
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
    }

    init {
        imu.write("t_ns,sensor,x,y,z,bias_x,bias_y,bias_z\n")
        frames.write("t_ns,camera_ns,file,tx,ty,tz,qx,qy,qz,qw,fx,fy,cx,cy,exposure_ns,tracking\n")
        depths.write("t_ns,raw,dense,rgb,tx,ty,tz,qx,qy,qz,qw,rgb_fx,rgb_fy,rgb_cx,rgb_cy\n")
        writeInfo(context, cameraId, fps)
    }

    /** While recording: sensors on. Call again after a pause. */
    fun start() {
        if (listening || closed) return
        listening = true
        // 0 = as fast as the phone allows (about 400 Hz with HIGH_SAMPLING_RATE_SENSORS, else 200 Hz).
        accel?.let { sensors.registerListener(listener, it, 0, imuHandler) }
        gyro?.let { sensors.registerListener(listener, it, 0, imuHandler) }
    }

    fun stop() {
        if (!listening) return
        listening = false
        sensors.unregisterListener(listener)
    }

    /** Render thread, every frame while recording (tracking or not). Copies the luma and returns. */
    fun frame(frame: Frame, camera: Camera) {
        if (closed) return
        val ns = frame.timestamp
        if (ns - lastNs < MIN_GAP_NS) return // at 60 fps, every other frame
        lastNs = ns
        val buf = buffers.poll()
        if (buf == null) { dropped++; return } // the worker is behind
        val image = try { frame.acquireCameraImage() } catch (e: Exception) { buffers.add(buf); return }
        val cameraNs = frame.androidCameraTimestamp
        try {
            if (image.width != cpuW || image.height != cpuH) { buffers.add(buf); return }
            val plane = image.planes[0]
            val src = plane.buffer
            val row = plane.rowStride
            for (y in 0 until cpuH) {
                src.position(y * row)
                src.get(buf, y * cpuW, cpuW)
            }
        } finally {
            image.close()
        }
        val pose = camera.pose
        val q = pose.rotationQuaternion
        val intr = camera.imageIntrinsics
        val f = intr.focalLength
        val c = intr.principalPoint
        val s = step.toFloat()
        val exposure = try { frame.imageMetadata.getLong(ImageMetadata.SENSOR_EXPOSURE_TIME) } catch (e: Exception) { 0L }
        val state = camera.trackingState.name
        val name = "cam/$ns.jpg"
        // Line now (render thread order); the image is written by the worker.
        val line = String.format(
            Locale.US, "%d,%d,%s,%.5f,%.5f,%.5f,%.6f,%.6f,%.6f,%.6f,%.3f,%.3f,%.3f,%.3f,%d,%s\n",
            ns, cameraNs, name, pose.tx(), pose.ty(), pose.tz(), q[0], q[1], q[2], q[3],
            f[0] / s, f[1] / s, (c[0] + 0.5f) / s - 0.5f, (c[1] + 0.5f) / s - 0.5f, exposure, state,
        )
        pending.incrementAndGet()
        try { worker.execute {
            try {
                if (!closed) {
                    File(dir, name).outputStream().use { out -> jpeg(buf, out) }
                    synchronized(frames) { frames.write(line) }
                    saved++
                }
            } catch (e: Exception) {
                dropped++
            } finally {
                buffers.add(buf)
                pending.decrementAndGet()
            }
        } } catch (e: java.util.concurrent.RejectedExecutionException) {
            buffers.add(buf); pending.decrementAndGet() // closed meanwhile
        }
    }

    /**
     * Render thread, when Memap takes a depth frame: [raw] is ARCore's raw depth (already copied),
     * [conf] its open confidence image, [shared] the camera image if one is open this frame.
     */
    fun depth(frame: Frame, camera: Camera, raw: com.signmapper.app.geo.DepthImage, conf: android.media.Image, shared: android.media.Image?) {
        if (closed || pending.get() >= POOL) return
        val ns = frame.timestamp
        val dense = try {
            frame.acquireDepthImage16Bits().use { KeyframeRecorder.copyDepth(it, conf, camera) }
        } catch (e: Exception) { null }
        val image = shared ?: try { frame.acquireCameraImage() } catch (e: Exception) { null }
        val nv21 = try {
            image?.takeIf { it.width == cpuW && it.height == cpuH }?.let { ArRenderer.yuvToNv21(it) }
        } finally {
            if (shared == null) image?.close()
        }
        val pose = camera.pose
        val q = pose.rotationQuaternion
        val intr = camera.imageIntrinsics
        val f = intr.focalLength
        val c = intr.principalPoint
        val s = step.toFloat()
        val line = String.format(
            Locale.US, "%d,depth/%d.raw.depth,%s,%s,%.5f,%.5f,%.5f,%.6f,%.6f,%.6f,%.6f,%.3f,%.3f,%.3f,%.3f\n",
            ns, ns, if (dense != null) "depth/$ns.dense.depth" else "", if (nv21 != null) "rgb/$ns.jpg" else "",
            pose.tx(), pose.ty(), pose.tz(), q[0], q[1], q[2], q[3],
            f[0] / s, f[1] / s, (c[0] + 0.5f) / s - 0.5f, (c[1] + 0.5f) / s - 0.5f,
        )
        pending.incrementAndGet()
        try { worker.execute {
            try {
                if (!closed) {
                    File(depthDir, "$ns.raw.depth").writeBytes(raw.toBytes())
                    dense?.let { File(depthDir, "$ns.dense.depth").writeBytes(it.toBytes()) }
                    nv21?.let { File(rgbDir, "$ns.jpg").outputStream().use { out -> colorJpeg(it, out) } }
                    synchronized(depths) { depths.write(line) }
                    depthSaved++
                }
            } catch (e: Exception) {
                // a lost depth sample is fine
            } finally {
                pending.decrementAndGet()
            }
        } } catch (e: java.util.concurrent.RejectedExecutionException) {
            pending.decrementAndGet()
        }
    }

    /** The full NV21 camera image at the small size, in colour (worker thread). */
    private val small = ByteArray(outW * outH * 3 / 2)

    private fun colorJpeg(full: ByteArray, out: java.io.OutputStream) {
        val n = step * step
        for (y in 0 until outH) {
            val y0 = y * step
            for (x in 0 until outW) {
                val x0 = x * step
                var sum = 0
                for (dy in 0 until step) {
                    val r = (y0 + dy) * cpuW + x0
                    for (dx in 0 until step) sum += full[r + dx].toInt() and 0xFF
                }
                small[y * outW + x] = (sum / n).toByte()
            }
        }
        // Chroma: the nearest source sample (V, U pairs at half resolution).
        for (cy in 0 until outH / 2) {
            val src = cpuW * cpuH + ((cy * step).coerceAtMost(cpuH / 2 - 1)) * cpuW
            val dst = outW * outH + cy * outW
            for (cx in 0 until outW / 2) {
                val sx = (cx * step).coerceAtMost(cpuW / 2 - 1) * 2
                small[dst + cx * 2] = full[src + sx]
                small[dst + cx * 2 + 1] = full[src + sx + 1]
            }
        }
        YuvImage(small, ImageFormat.NV21, outW, outH, null).compressToJpeg(Rect(0, 0, outW, outH), JPEG_QUALITY, out)
    }

    /** Box-averages [step]×[step] blocks into a greyscale JPEG (NV21 with grey chroma). */
    private val nv21 = ByteArray(outW * outH * 3 / 2).also { java.util.Arrays.fill(it, outW * outH, it.size, 128.toByte()) }

    private fun jpeg(full: ByteArray, out: java.io.OutputStream) {
        val n = step * step
        for (y in 0 until outH) {
            val y0 = y * step
            for (x in 0 until outW) {
                val x0 = x * step
                var sum = 0
                for (dy in 0 until step) {
                    val r = (y0 + dy) * cpuW + x0
                    for (dx in 0 until step) sum += full[r + dx].toInt() and 0xFF
                }
                nv21[y * outW + x] = (sum / n).toByte()
            }
        }
        YuvImage(nv21, ImageFormat.NV21, outW, outH, null).compressToJpeg(Rect(0, 0, outW, outH), JPEG_QUALITY, out)
    }

    /** Ends the log: sensors off, waits for the last images, closes the files. Any thread. */
    fun close() {
        if (closed) return
        stop()
        worker.shutdown()
        runCatching { worker.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS) }
        closed = true
        imuHandler.post {
            runCatching { imu.close() }
            imuThread.quitSafely()
        }
        runCatching { synchronized(frames) { frames.close() } }
        runCatching { synchronized(depths) { depths.close() } }
        runCatching {
            val f = File(dir, "info.json")
            val o = JSONObject(f.readText())
            o.put("framesSaved", saved).put("framesDropped", dropped).put("depthSaved", depthSaved)
            f.writeText(o.toString(2))
        }
    }

    private fun writeInfo(context: Context, cameraId: String, fps: Int) {
        val o = JSONObject()
            .put("format", 1)
            .put("phone", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android", Build.VERSION.SDK_INT)
            .put("cameraId", cameraId)
            .put("cpuImage", JSONArray(listOf(cpuW, cpuH)))
            .put("image", JSONArray(listOf(outW, outH)))
            .put("scale", step)
            .put("fps", fps)
            .put("jpegQuality", JPEG_QUALITY)
        runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val ch = cm.getCameraCharacteristics(cameraId)
            fun floats(a: FloatArray?) = a?.let { JSONArray(it.map { v -> v.toDouble() }) }
            ch.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.let { o.put("lensIntrinsics", floats(it)) }
            ch.get(CameraCharacteristics.LENS_DISTORTION)?.let { o.put("lensDistortion", floats(it)) }
            ch.get(CameraCharacteristics.LENS_POSE_TRANSLATION)?.let { o.put("lensPoseTranslation", floats(it)) }
            ch.get(CameraCharacteristics.LENS_POSE_ROTATION)?.let { o.put("lensPoseRotation", floats(it)) }
            ch.get(CameraCharacteristics.LENS_POSE_REFERENCE)?.let { o.put("lensPoseReference", it) }
            ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)?.let {
                o.put("timestampSource", if (it == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) "REALTIME" else "UNKNOWN")
            }
            ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { o.put("activeArray", JSONArray(listOf(it.left, it.top, it.right, it.bottom))) }
            ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.let { o.put("pixelArray", JSONArray(listOf(it.width, it.height))) }
            ch.get(CameraCharacteristics.SENSOR_ORIENTATION)?.let { o.put("sensorOrientation", it) }
        }
        val list = JSONArray()
        for (s in listOfNotNull(accel, gyro)) {
            list.put(
                JSONObject().put("type", s.stringType).put("name", s.name).put("vendor", s.vendor)
                    .put("resolution", s.resolution.toDouble()).put("maxRange", s.maximumRange.toDouble())
                    .put("minDelayUs", s.minDelay).put("fifo", s.fifoReservedEventCount),
            )
        }
        o.put("sensors", list)
        File(dir, "info.json").writeText(o.toString(2))
    }

    companion object {
        private const val POOL = 6
        /** ~30 frames a second at most. */
        private const val MIN_GAP_NS = 30_000_000L
        private const val JPEG_QUALITY = 85
    }
}
