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
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.signmapper.app.AppState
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

    // ----- render thread -----
    @Volatile var session: Session? = null
        private set
    @Volatile var pinsForGl: List<Pin> = initial.pins
        private set
    @Volatile var photosForGl: List<PhotoPin> = initial.photos
        private set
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
                val ns = Session(activity)
                created = ns
                // Largest CPU image, so photos from the AR feed are as sharp as possible (~1080p).
                val filter = CameraConfigFilter(ns).setFacingDirection(CameraConfig.FacingDirection.BACK)
                val best = ns.getSupportedCameraConfigs(filter).maxByOrNull { it.imageSize.width * it.imageSize.height }
                if (best != null) ns.cameraConfig = best
                val config = Config(ns)
                config.focusMode = Config.FocusMode.AUTO
                config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                config.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                config.lightEstimationMode = Config.LightEstimationMode.DISABLED
                if (ns.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) config.depthMode = Config.DepthMode.AUTOMATIC
                ns.configure(config)
                val cm = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                sensorOrientation = try {
                    cm.getCameraCharacteristics(ns.cameraConfig.cameraId).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                } catch (e: Exception) {
                    90
                }
                session = ns
            } catch (e: Exception) {
                created?.close()
                return "AR isn't available: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        val active = session ?: return null
        return try {
            active.resume()
            null
        } catch (e: Exception) {
            "Couldn't start the camera: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun pause() {
        session?.pause()
        savePoints()
    }

    /** True once the user ends the scan; the screen then calls [close] after rendering stops. */
    var finished = false
        private set

    /** Ends the scan and saves everything. */
    fun finish() {
        finished = true
        savePoints()
        save()
    }

    /** Releases the camera. Call only after the render thread has stopped. */
    fun close() {
        val s = session
        session = null
        s?.close()
    }

    // ----- pins and photos (UI thread) -----

    fun addPin(x: Float, y: Float, z: Float, color: Int) {
        val p = Pin(x = x, y = y, z = z, color = color)
        commitScan(scan.copy(pins = scan.pins + p))
        selectedPinId = p.id
    }

    fun updatePin(p: Pin) = commitScan(scan.copy(pins = scan.pins.map { if (it.id == p.id) p else it }))

    fun deletePin(id: String) {
        commitScan(scan.copy(pins = scan.pins.filter { it.id != id }))
        if (selectedPinId == id) selectedPinId = null
    }

    fun addPhoto(p: PhotoPin) = commitScan(scan.copy(photos = scan.photos + p))

    private fun commitScan(s: Scan) {
        scan = s
        pinsForGl = s.pins
        photosForGl = s.photos
        save()
    }

    private fun save() {
        val s = scan
        AppState.io.launch { store.save(s) }
    }

    private fun savePoints() {
        val snap = points.snapshot()
        if (snap.isEmpty()) return
        val id = scan.id
        AppState.io.launch { store.savePoints(id, snap, snap.size / 3) }
    }
}

/** Keeps at most one point per small cube of space, so walking around doesn't pile up duplicates. */
class PointAccumulator(private val voxel: Float = 0.04f, private val max: Int = 400_000) {
    private val seen = HashSet<Long>()
    private var xyz = FloatArray(30_000)
    var count = 0
        private set
    @Volatile var version = 0
        private set

    @Synchronized
    fun add(x: Float, y: Float, z: Float) {
        if (count >= max) return
        val key = key(x, y, z)
        if (!seen.add(key)) return
        if ((count + 1) * 3 > xyz.size) xyz = xyz.copyOf(xyz.size * 2)
        xyz[count * 3] = x
        xyz[count * 3 + 1] = y
        xyz[count * 3 + 2] = z
        count++
        version++
    }

    @Synchronized
    fun snapshot(): FloatArray = xyz.copyOf(count * 3)

    private fun key(x: Float, y: Float, z: Float): Long {
        val off = 1 shl 20
        val ix = (floor(x / voxel).toLong() + off) and 0x1FFFFF
        val iy = (floor(y / voxel).toLong() + off) and 0x1FFFFF
        val iz = (floor(z / voxel).toLong() + off) and 0x1FFFFF
        return (ix shl 42) or (iy shl 21) or iz
    }
}
