package com.signmapper.app.ar

import android.app.Activity
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import android.graphics.BitmapFactory
import com.google.ar.core.ArCoreApk
import com.google.ar.core.AugmentedImageDatabase
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Session
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import com.signmapper.app.AppState
import com.signmapper.app.export.KeyframeInfo
import com.signmapper.app.geo.DepthImage
import com.signmapper.app.splat.SplatJobs
import kotlin.math.roundToInt
import com.signmapper.app.geo.Drift
import java.io.ByteArrayOutputStream
import com.signmapper.app.data.MarkerSighting
import com.signmapper.app.data.Pin
import com.signmapper.app.data.PhotoPin
import com.signmapper.app.data.Scan
import com.signmapper.app.data.ScanStore
import kotlinx.coroutines.launch
import kotlin.math.floor

/**
 * One AR scan in progress. Lives above the screens so the session, pins and point cloud
 * survive a trip into the photo editor and back. UI-thread state is Compose state;
 * the render thread reads the @Volatile copies.
 */
class LiveScan(initial: Scan, private val store: ScanStore) {

    // ----- UI thread -----
    var scan by mutableStateOf(initial)
        private set
    var status by mutableStateOf("Starting the camera…")
    var tracking by mutableStateOf(false)
    var pointCount by mutableIntStateOf(0)
    /** Pin id to screen position (px in the AR view), updated by the render thread. */
    var pinScreen by mutableStateOf<Map<String, Offset>>(emptyMap())
    var selectedPinId by mutableStateOf<String?>(null)
    /** True while turning too fast for sharp keyframes (the scan shows "Turn slower"). */
    var turnSlower by mutableStateOf(false)

    /** The camera's frame rate (30, or 60 where the phone offers it at full size). */
    /** True once recording dropped to 30 fps because the phone got warm ([coolDown]). */
    @Volatile var cooled = false
        private set

    /**
     * Switches the camera to 30 fps at the same image size, keeping depth (main thread). Pauses the
     * camera for a moment; ARCore keeps its map, so tracking carries on. Returns a message to show,
     * or null if there is no such mode or it failed (it then stays at 60 fps).
     */
    fun coolDown(): String? {
        val s = session ?: return null
        // With 12 MP stills the app runs the camera itself; changing its mode would mean reopening it.
        if (fps < 60 || cooled || stillCamera != null) return null
        return try {
            val now = s.cameraConfig
            val filter = CameraConfigFilter(s).setFacingDirection(CameraConfig.FacingDirection.BACK)
                .setTargetFps(java.util.EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30))
            val slow = s.getSupportedCameraConfigs(filter).firstOrNull {
                it.imageSize == now.imageSize && it.textureSize == now.textureSize && it.fpsRange.upper < 60
            } ?: return null
            s.pause()
            s.cameraConfig = slow
            if (!s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
                s.cameraConfig = now
                s.resume()
                return null
            }
            s.resume()
            fps = slow.fpsRange.upper
            cooled = true
            "Phone is warm: recording at 30 fps now"
        } catch (e: Exception) {
            runCatching { s.resume() }
            null
        }
    }

    @Volatile var fps = 30
        private set
    /** False until the user taps Start: the camera runs and tracks, but nothing is recorded. */
    var started by mutableStateOf(false)
        private set
    /** [started], for the render thread. */
    @Volatile var recording = false
        private set

    fun start() {
        started = true
        recording = true
        track?.start()
    }

    /** MeMapB: raw sensors, small frames and ARCore's path for a home-grown tracker (track/, ar/TrackLog.kt). */
    @Volatile var track: TrackLog? = null
        private set

    /** Keyframes saved for splat training (also read by the render thread to stop at the cap). */
    var keyframeCount by mutableIntStateOf(0)
        private set

    /** Frame times, memory and heat every 5 s while recording (perf.csv), to find what slows long scans. */
    val perf = PerfLog()

    /** How sure the depth is, area by area: colours the points and places the warning triangles. */
    val confidence = com.signmapper.app.geo.ConfidenceGrid()

    /** Screen positions of the warning triangles in view (render thread → UI). */
    var warnScreen by mutableStateOf<List<Offset>>(emptyList())

    /** Triangles just cleared: screen position and 0..1 of their fade (green pop). */
    var clearedScreen by mutableStateOf<List<Pair<Offset, Float>>>(emptyList())

    // ----- clock (set by the render thread, read anywhere) -----
    /** ARCore timestamp of the latest frame, and of the scan's first. */
    @Volatile var frameNs = 0L
        private set
    @Volatile private var clockStartNs = initial.clockStartNs

    fun tick(timestampNs: Long) {
        if (clockStartNs == 0L && recording) clockStartNs = timestampNs
        frameNs = timestampNs
    }

    /** Seconds into the scan of the latest frame (-1 before the first). */
    fun now(): Float = if (frameNs == 0L || clockStartNs == 0L) -1f else (frameNs - clockStartNs) / 1e9f

    // ----- render thread -----
    @Volatile var session: Session? = null
        private set
    /** Set with the "12 MP stills" toggle: runs the camera for ARCore and keeps full-size stills. */
    @Volatile var stillCamera: StillCamera? = null
        private set
    @Volatile var pinsForGl: List<Pin> = initial.pins
        private set
    @Volatile var photosForGl: List<PhotoPin> = initial.photos
        private set
    @Volatile var markersForGl: List<MarkerSighting> = initial.markers
        private set

    /** When each marker was last read well (ms clock), for the ✓ on its label. */
    val markerReadAt = androidx.compose.runtime.mutableStateMapOf<Int, Long>()
    @Volatile var wantPin = false
    @Volatile var wantPhoto = false
    @Volatile var sensorOrientation = 90
        private set
    val points = PointAccumulator()

    private var installRequested = false

    /**
     * Creates the session if needed and resumes it. Returns an error message, or null when running
     * (or when ARCore is being installed: call again on the next resume).
     */
    fun resume(activity: Activity): String? {
        if (session == null) {
            var created: Session? = null
            try {
                if (ArCoreApk.getInstance().requestInstall(activity, !installRequested) ==
                    ArCoreApk.InstallStatus.INSTALL_REQUESTED
                ) {
                    installRequested = true
                    return null
                }
                // 12 MP stills: ARCore shares the camera so a full-size JPEG output can be added (StillCamera).
                val ns = if (scan.stills) Session(activity, java.util.EnumSet.of(Session.Feature.SHARED_CAMERA)) else Session(activity)
                created = ns
                // Largest CPU image, so photos from the AR feed are as sharp as possible (~1080p), at
                // 60 fps where the phone offers it at that size: each frame is then exposed for at most
                // 1/60 s, so turning smears half as much, and tracking copes better with quick moves.
                val filter = CameraConfigFilter(ns).setFacingDirection(CameraConfig.FacingDirection.BACK)
                    // With 12 MP stills, 30 fps only: 1080p at 60 fps plus the full-size JPEG stream stopped
                    // the camera on a Pixel 6 Pro ("Camera error 4").
                    .setTargetFps(
                        if (scan.stills) java.util.EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30)
                        else java.util.EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30, CameraConfig.TargetFps.TARGET_FPS_60),
                    )
                val configs = ns.getSupportedCameraConfigs(filter)
                val area = configs.maxOfOrNull { it.imageSize.width * it.imageSize.height }
                val largest = configs.filter { it.imageSize.width * it.imageSize.height == area }
                // Fastest first; a mode without depth is passed over (fusion and refining need it).
                for (c in largest.sortedByDescending { it.fpsRange.upper }) {
                    ns.cameraConfig = c
                    fps = c.fpsRange.upper
                    if (ns.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) break
                }
                val config = Config(ns)
                // Fixed focus (ARCore's tracking-tuned distance): no focus hunting, and the lens geometry stays
                // the same for every keyframe, which splat training needs. Things closer than ~0.5 m are softer.
                config.focusMode = Config.FocusMode.FIXED
                config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                config.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                config.lightEstimationMode = Config.LightEstimationMode.DISABLED
                if (ns.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) config.depthMode = Config.DepthMode.AUTOMATIC
                markerDatabase(activity, ns)?.let { config.augmentedImageDatabase = it }
                ns.configure(config)
                val cm = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                sensorOrientation = try {
                    cm.getCameraCharacteristics(ns.cameraConfig.cameraId).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                } catch (e: Exception) {
                    90
                }
                runCatching {
                    val size = ns.cameraConfig.imageSize
                    track = TrackLog(activity, java.io.File(store.scanDir(scan.id), "track"), ns.cameraConfig.cameraId, size.width, size.height, fps)
                }
                if (scan.stills) stillCamera = StillCamera(activity, ns) { k, jpeg, length ->
                    val id = scan.id
                    AppState.io.launch { store.addStill(id, k, jpeg, length) }
                }
                session = ns
            } catch (e: Exception) {
                created?.close()
                return "AR isn't available: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        val active = session ?: return null
        if (recording) track?.start()
        stillCamera?.let { cam ->
            // The camera opens in the background; ARCore resumes once it has.
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            cam.open { message -> if (message != null) main.post { status = message } }
            return null
        }
        return try {
            active.resume()
            null
        } catch (e: Exception) {
            "Couldn't start the camera: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun pause() {
        session?.pause()
        stillCamera?.closeCamera()
        track?.stop()
        perf.pause()
        // A finished scan was saved (and cleaned) already; saving again would undo the cleaning.
        if (!finished) savePoints()
    }

    /** True once the user ends the scan; the screen then calls [close] after rendering stops. */
    var finished = false
        private set

    /**
     * Ends the scan and saves everything; returns false if it was never started, in which case the
     * empty scan is deleted instead.
     */
    fun finish(): Boolean {
        finished = true
        if (!recording) {
            val id = scan.id
            AppState.io.launch { store.delete(id) }
            return false
        }
        savePoints()
        save()
        track?.let { t -> AppState.io.launch { t.close() } }
        // After the saves above (same queue): refine the camera path (SLAM: ICP, places seen again,
        // markers), then drop points seen in only one frame or seen through by the keyframes'
        // depth, then fuse all depth frames into smoother surface points (TSDF). Splat training
        // waits meanwhile, so the two heavy jobs don't share the phone.
        val id = scan.id
        SplatJobs.hold()
        AppState.processing[id] = false
        AppState.io.launch {
            AppState.processing[id] = true // saved; the viewer can read it as it is meanwhile
            try {
                runCatching { store.refine(id) }
                runCatching { store.cleanPoints(id) }
                runCatching { store.fuseDepth(id) }
            } finally {
                AppState.processing.remove(id)
                SplatJobs.release()
            }
        }
        return true
    }

    /** Releases the camera. Call only after the render thread has stopped. */
    fun close() {
        val s = session
        session = null
        s?.close()
        stillCamera?.release()
        track?.let { t -> AppState.io.launch { t.close() } }
    }

    // ----- pins and photos (UI thread) -----

    fun addPin(x: Float, y: Float, z: Float, color: Int) {
        val p = Pin(x = x, y = y, z = z, color = color, t = now())
        commitScan(scan.copy(pins = scan.pins + p))
        selectedPinId = p.id
    }

    fun updatePin(p: Pin) = commitScan(scan.copy(pins = scan.pins.map { if (it.id == p.id) p else it }))

    fun deletePin(id: String) {
        commitScan(scan.copy(pins = scan.pins.filter { it.id != id }))
        if (selectedPinId == id) selectedPinId = null
    }

    fun addPhoto(p: PhotoPin) = commitScan(scan.copy(photos = scan.photos + p.copy(t = now())))

    private var depthFrames = 0

    /** Keeps one depth frame (pose, seconds into the scan, depth) for depth fusion, in the background. */
    fun addDepthFrame(pose: FloatArray, t: Float, depth: DepthImage) {
        if (depthFrames >= MAX_DEPTH_FRAMES) return
        val index = depthFrames++
        val id = scan.id
        AppState.io.launch { store.saveDepthFrame(id, index, pose, t, depth) }
    }

    /** Saves a keyframe (JPEG in sensor orientation + pose) for splat training, in the background. */
    fun addKeyframe(k: CapturedKeyframe) {
        val index = keyframeCount++
        val id = scan.id
        AppState.io.launch {
            k.depth?.let { store.saveKeyframeDepth(id, String.format(java.util.Locale.US, "keyframes/kf_%04d.depth", index), it) }
            val jpeg = ByteArrayOutputStream()
            YuvImage(k.toNv21(), ImageFormat.NV21, k.width, k.height, null).compressToJpeg(Rect(0, 0, k.width, k.height), 90, jpeg)
            store.addKeyframe(
                id,
                KeyframeInfo(String.format(java.util.Locale.US, "keyframes/kf_%04d.jpg", index), k.pose, k.intrinsics, k.width, k.height, k.timestampNs, k.sharpness, k.exposure),
                jpeg.toByteArray(),
            )
        }
    }

    /**
     * A printed marker was seen at [pose] (a good view, see ArRenderer.trackMarkers). Keeps one pose
     * per marker: the average of its sightings in the last 1.5 s (saved when it moves more than 1 cm).
     * [scale] is ARCore's estimate of the printed width over the expected width. Returns a message
     * to show: "Marker N found" the first time, or a warning when it looks printed at the wrong size.
     */
    fun markerSeen(number: Int, pose: FloatArray, scale: Float): String? {
        // Log every sighting (about twice a second), for drift correction when the scan returns to it.
        val t = now()
        markerReadAt[number] = System.currentTimeMillis()
        if (t >= 0f && scan.sightings.size < MAX_SIGHTINGS) {
            scan = scan.copy(sightings = scan.sightings + MarkerSighting(number, pose, t))
        }
        val recent = scan.sightings.filter { it.number == number && t - it.t <= Drift.AVERAGE_WINDOW }.map { it.pose }
        val avg = if (recent.isEmpty()) pose else Drift.averagePose(recent)
        val message = scaleWarning(number, scale)
        val old = scan.markers.firstOrNull { it.number == number }
        if (old != null) {
            val dx = old.pose[0] - avg[0]; val dy = old.pose[1] - avg[1]; val dz = old.pose[2] - avg[2]
            // Re-centre once the reading moves 1 cm (2 cm left visible offsets on small markers).
            if (dx * dx + dy * dy + dz * dz < 0.01f * 0.01f) return message
        }
        commitScan(scan.copy(markers = scan.markers.filter { it.number != number } + MarkerSighting(number, avg, t)))
        return if (old == null) "Marker $number found" else message
    }

    private val scales = HashMap<Int, ArrayDeque<Float>>()
    private val scaleWarned = HashSet<Int>()

    /**
     * Once a marker has been seen 10+ times, ARCore's estimate of its printed width settles; if the
     * median is more than 8% off, the sheet was likely printed with "Fit to page" (positions from it
     * are then slightly off). Warns once per marker per scan.
     */
    private fun scaleWarning(number: Int, scale: Float): String? {
        if (scale <= 0f || number in scaleWarned) return null
        val list = scales.getOrPut(number) { ArrayDeque() }
        list.addLast(scale)
        while (list.size > 30) list.removeFirst()
        if (list.size < 10) return null
        val median = list.sorted()[list.size / 2]
        if (median in 0.92f..1.08f) return null
        scaleWarned += number
        return "Marker $number looks printed at ${(median * 100).roundToInt()}% of its size: reprint at 100% (\"Actual size\")"
    }

    private fun commitScan(s: Scan) {
        scan = s
        pinsForGl = s.pins
        photosForGl = s.photos
        markersForGl = s.markers
        save()
    }

    private fun save() {
        val s = scan.copy(clockStartNs = clockStartNs)
        AppState.io.launch { store.save(s) }
    }

    private fun savePoints() {
        val perfCsv = perf.text()
        val perfId = scan.id
        AppState.io.launch { store.savePerf(perfId, perfCsv) }
        val (snap, colors) = points.snapshotWithColors()
        if (snap.isEmpty()) return
        val times = points.snapshotTimes().copyOf(snap.size / 3)
        val hits = points.snapshotHits().copyOf(snap.size / 3)
        val id = scan.id
        AppState.io.launch {
            store.savePoints(id, snap, snap.size / 3)
            store.saveColors(id, colors)
            store.saveTimes(id, times)
            store.saveHits(id, hits)
        }
    }
}

/**
 * Keeps at most one point per small cube of space, so walking around doesn't pile up duplicates.
 * Each point also keeps a colour from the camera, averaged over every time it is seen (0 = none yet),
 * its position averaged over every sample that landed in its cube, and how many camera frames
 * measured it ([hits], counted once per [beginFrame]); one-frame points are mostly noise.
 */
class PointAccumulator(private val voxel: Float = 0.04f, private val max: Int = 400_000) {
    private val index = HashMap<Long, Int>()
    private var xyz = FloatArray(30_000)
    private var rgb = IntArray(10_000)
    private var seenCount = ByteArray(10_000)
    private var samples = ByteArray(10_000)   // samples averaged into the position (capped)
    private var hits = ByteArray(10_000)      // distinct frames, unsigned, capped at 255
    private var lastFrame = IntArray(10_000)
    private var frame = 0
    /** Seconds into the scan when each point was first recorded (for drift correction). */
    private var times = FloatArray(10_000)
    var count = 0
        private set
    @Volatile var version = 0
        private set

    /** Call once per camera frame, before its points are added. */
    @Synchronized
    fun beginFrame() { frame++ }

    @Synchronized
    fun add(x: Float, y: Float, z: Float, color: Int = 0, t: Float = -1f) {
        val key = key(x, y, z)
        val old = index[key]
        if (old != null) {
            if (color != 0) blend(old, color)
            // Running mean of the samples (capped, so the point can still settle a little).
            val n = (samples[old].toInt() and 0xFF) + 1
            xyz[old * 3] += (x - xyz[old * 3]) / n
            xyz[old * 3 + 1] += (y - xyz[old * 3 + 1]) / n
            xyz[old * 3 + 2] += (z - xyz[old * 3 + 2]) / n
            if (n < 100) samples[old] = n.toByte()
            if (lastFrame[old] != frame) {
                lastFrame[old] = frame
                val h = hits[old].toInt() and 0xFF
                if (h < 255) hits[old] = (h + 1).toByte()
            }
            return
        }
        if (count >= max) return
        if ((count + 1) * 3 > xyz.size) xyz = xyz.copyOf(xyz.size * 2)
        if (count + 1 > rgb.size) {
            rgb = rgb.copyOf(rgb.size * 2)
            seenCount = seenCount.copyOf(seenCount.size * 2)
            times = times.copyOf(times.size * 2)
            samples = samples.copyOf(samples.size * 2)
            hits = hits.copyOf(hits.size * 2)
            lastFrame = lastFrame.copyOf(lastFrame.size * 2)
        }
        index[key] = count
        xyz[count * 3] = x
        xyz[count * 3 + 1] = y
        xyz[count * 3 + 2] = z
        times[count] = t
        samples[count] = 1
        hits[count] = 1
        lastFrame[count] = frame
        if (color != 0) blend(count, color)
        count++
        version++
    }

    /** Running average, capped so later views still shift the colour a little. */
    private fun blend(i: Int, color: Int) {
        val n = seenCount[i].toInt()
        if (n == 0) {
            rgb[i] = color or (0xFF shl 24)
        } else {
            val c = rgb[i]
            fun mix(shift: Int) = (((c shr shift) and 0xFF) * n + ((color shr shift) and 0xFF)) / (n + 1)
            rgb[i] = (0xFF shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
        }
        if (n < 15) seenCount[i] = (n + 1).toByte()
    }

    @Synchronized
    fun snapshot(): FloatArray = xyz.copyOf(count * 3)

    /** Points and their colours, taken together. */
    @Synchronized
    fun snapshotWithColors(): Pair<FloatArray, IntArray> = xyz.copyOf(count * 3) to rgb.copyOf(count)

    @Synchronized
    fun snapshotTimes(): FloatArray = times.copyOf(count)

    /** Frames that measured each point (unsigned bytes). */
    @Synchronized
    fun snapshotHits(): ByteArray = hits.copyOf(count)

    private fun key(x: Float, y: Float, z: Float): Long {
        val off = 1 shl 20
        val ix = (floor(x / voxel).toLong() + off) and 0x1FFFFF
        val iy = (floor(y / voxel).toLong() + off) and 0x1FFFFF
        val iz = (floor(z / voxel).toLong() + off) and 0x1FFFFF
        return (ix shl 42) or (iy shl 21) or iz
    }
}

/** Cap on depth frames kept for fusion (about 20 minutes at 2 a second, ~40 KB each). */
private const val MAX_DEPTH_FRAMES = 2400

/** Cap on logged marker sightings per scan (about 20 minutes of a marker in view, at 2 a second). */
private const val MAX_SIGHTINGS = 2500

/**
 * Printed width of a marker pattern, from its number (tools/make_markers.py): 1-8 are 7.5 in
 * (190.5 mm), 9-16 the small set at 4 in (101.6 mm).
 */
fun markerWidth(n: Int): Float = if (n >= 9) 0.1016f else 0.1905f

/** The bundled marker patterns (assets/markers/marker_NN.png), named "marker_N". Null if none load. */
private fun markerDatabase(activity: Activity, session: Session): AugmentedImageDatabase? {
    val names = activity.assets.list("markers")?.filter { it.endsWith(".png") }?.sorted() ?: return null
    if (names.isEmpty()) return null
    // ARCore analyses each pattern when it's added, which took seconds on every new scan (on the
    // main thread, before the screen could even show). Build it once and keep it ready-made.
    val cache = java.io.File(activity.filesDir, "markers-${(names.joinToString(",") + "|small9").hashCode()}.imgdb")
    if (cache.exists()) {
        runCatching { cache.inputStream().use { return AugmentedImageDatabase.deserialize(session, it) } }
        cache.delete()
    }
    val db = AugmentedImageDatabase(session)
    var added = 0
    for (file in names) {
        val n = file.removePrefix("marker_").removeSuffix(".png").toIntOrNull() ?: continue
        val bmp = activity.assets.open("markers/$file").use { BitmapFactory.decodeStream(it) } ?: continue
        try {
            db.addImage("marker_$n", bmp, markerWidth(n))
            added++
        } catch (e: Exception) {
            // ARCore rejected this pattern (too few features); the others still work.
        }
    }
    if (added == 0) return null
    runCatching {
        val tmp = java.io.File(cache.path + ".tmp")
        tmp.outputStream().use { db.serialize(it) }
        tmp.renameTo(cache)
    }
    return db
}

/** Marker number from an augmented image name ("marker_3" -> 3). */
fun markerNumber(name: String): Int? = name.removePrefix("marker_").toIntOrNull()
