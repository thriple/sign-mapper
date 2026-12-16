package com.signmapper.app.map

import com.signmapper.app.ui.Ui
import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import com.signmapper.app.data.PhotoStore
import com.signmapper.app.export.ExportMarker
import com.signmapper.app.export.ExportPhoto
import com.signmapper.app.export.ExportPin
import com.signmapper.app.export.HtmlExport
import android.content.Intent
import android.widget.Toast
import androidx.compose.material.icons.filled.Share
import androidx.compose.runtime.rememberCoroutineScope
import androidx.core.content.FileProvider
import com.signmapper.app.geo.Trim
import com.signmapper.app.geo.Far
import java.io.File
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.signmapper.app.AppState
import com.signmapper.app.ar.ArRenderer
import com.signmapper.app.data.Pin
import com.signmapper.app.geo.Align
import com.signmapper.app.geo.YawTransform
import com.signmapper.app.data.PhotoPin
import com.signmapper.app.data.Scan
import com.signmapper.app.data.ScanStore
import com.signmapper.app.render.MarkRenderer
import com.signmapper.app.ui.PinPanel
import com.signmapper.app.ui.palette
import com.signmapper.app.ui.pinLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import com.signmapper.app.splat.OrbitCamera
import com.signmapper.app.splat.SplatBar
import com.signmapper.app.splat.Haze
import com.signmapper.app.geo.FlatFaces
import com.signmapper.app.geo.PlanAngle
import com.signmapper.app.splat.SplatCloud
import com.signmapper.app.splat.SplatGlView
import com.signmapper.app.splat.SplatJobs
import com.signmapper.app.splat.SplatState
import com.signmapper.app.splat.PackedSplats
import com.signmapper.app.splat.SplatPack
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch

private enum class ViewMode { PLAN, THREE_D }

/** What the viewer needs, prepared once off the main thread. */
private class Prepared(
    val plan: PlanRaster?,
    val sample: FloatArray,     // up to ~60k points, x y z triples, for the 3D view
    val sampleColors: IntArray?, // one colour per sample point (0 = none), or null if the scan has none
    val wallAngle: Float,       // degrees to turn the plan so the main walls run straight across and down
    val floorY: Float,
    val ceilY: Float,
    val center: FloatArray,     // x y z
    val radius: Float,
    val points: FloatArray,     // every point shown (after trimming), for export
    val colors: IntArray?,
)

/** Top-down picture of the scan: one pixel per cell, brighter where more points fell. */
private class PlanRaster(val bmp: Bitmap, val minX: Float, val minZ: Float, val cell: Float)

private fun percentile(sorted: FloatArray, p: Float) = sorted[((sorted.size - 1) * p).toInt()]

/** [prepare], after Flat Surface mode when [flat] (kept as is if it finds no faces). */
private fun prepareFlat(points: FloatArray, colors: IntArray?, flat: Boolean): Prepared {
    val f = if (flat) FlatFaces.snap(points, colors).takeIf { it.points.size >= 9 } else null
    return if (f != null) prepare(f.points, f.colors) else prepare(points, colors)
}

private fun prepare(points: FloatArray, colors: IntArray?): Prepared {
    val n = points.size / 3
    if (n == 0) return Prepared(null, FloatArray(0), null, 0f, 0f, 2.5f, floatArrayOf(0f, 0f, 0f), 3f, points, colors)
    val ys = FloatArray(n) { points[it * 3 + 1] }.also { it.sort() }
    val floorY = percentile(ys, 0.05f)
    val ceilY = percentile(ys, 0.95f)
    // Leave out floor and ceiling so walls and furniture stand out in the plan.
    val lo = if (ceilY - floorY > 0.6f) floorY + 0.15f else Float.NEGATIVE_INFINITY
    val hi = if (ceilY - floorY > 0.6f) ceilY - 0.15f else Float.POSITIVE_INFINITY

    var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
    var minZ = Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
    var sx = 0.0; var sy = 0.0; var sz = 0.0
    for (i in 0 until n) {
        val x = points[i * 3]; val y = points[i * 3 + 1]; val z = points[i * 3 + 2]
        minX = min(minX, x); maxX = max(maxX, x); minZ = min(minZ, z); maxZ = max(maxZ, z)
        sx += x; sy += y; sz += z
    }
    val cell = max(0.03f, max(maxX - minX, maxZ - minZ) / 2048f)
    val w = ((maxX - minX) / cell).toInt() + 1
    val h = ((maxZ - minZ) / cell).toInt() + 1
    // Each point is shared between the 4 nearest cells (bilinear). Counting it in one cell made
    // stripes: fused points sit on a 3 cm grid, the same size as the cells, so whole columns of
    // points fell on cell edges and alternated between neighbours (user's desk scan, 2026-12-16).
    val counts = FloatArray(w * h)
    for (i in 0 until n) {
        val y = points[i * 3 + 1]
        if (y < lo || y > hi) continue
        val fx = (points[i * 3] - minX) / cell - 0.5f
        val fz = (points[i * 3 + 2] - minZ) / cell - 0.5f
        val x0 = floor(fx).toInt(); val z0 = floor(fz).toInt()
        val ax = fx - x0; val az = fz - z0
        for (dz in 0..1) for (dx in 0..1) {
            val cx = (x0 + dx).coerceIn(0, w - 1); val cz = (z0 + dz).coerceIn(0, h - 1)
            counts[cz * w + cx] += (if (dx == 0) 1f - ax else ax) * (if (dz == 0) 1f - az else az)
        }
    }
    // Shade by how many points stack in each cell, against a busy cell (90th percentile): walls stack
    // points over their whole height and show strongly; stray depth streaks (1-2 points) fade or vanish.
    val nonzero = FloatArray(counts.count { it > 0f })
    var nz = 0
    for (c in counts) if (c > 0f) nonzero[nz++] = c
    nonzero.sort()
    val ref = if (nz == 0) 1f else max(2f, nonzero[((nz - 1) * 0.9f).toInt()])
    val px = IntArray(w * h) { i ->
        val c = counts[i]
        if (c < 1.5f) 0 else ((min(1f, c / ref).toDouble().pow(0.7) * 255).toInt() shl 24) or 0xE0F7FA
    }
    val plan = PlanRaster(Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888), minX, minZ, cell)

    val stride = max(1, n / 60_000)
    val sample = FloatArray(((n + stride - 1) / stride) * 3)
    val sampleColors = colors?.let { IntArray(sample.size / 3) }
    var k = 0
    var i = 0
    while (i < n) {
        if (colors != null && sampleColors != null) sampleColors[k / 3] = colors[i]
        sample[k++] = points[i * 3]; sample[k++] = points[i * 3 + 1]; sample[k++] = points[i * 3 + 2]
        i += stride
    }
    val c = floatArrayOf((sx / n).toFloat(), (sy / n).toFloat(), (sz / n).toFloat())
    var r = 0f
    for (j in 0 until k / 3) {
        r = max(r, hypot(hypot(sample[j * 3] - c[0], sample[j * 3 + 1] - c[1]), sample[j * 3 + 2] - c[2]))
    }
    val angle = PlanAngle.wallAngle(sample, k / 3, lo, hi)
    return Prepared(plan, sample.copyOf(k), sampleColors, angle, floorY, ceilY, c, max(r, 1f), points, colors)
}

/** Which way a photo was facing, on the floor plane (x, z). */
private fun facing(p: PhotoPin): Pair<Float, Float> {
    val qx = p.pose[3]; val qy = p.pose[4]; val qz = p.pose[5]; val qw = p.pose[6]
    // Camera looks along -Z: rotate (0, 0, -1) by the quaternion.
    val fx = -(2f * (qx * qz + qw * qy))
    val fz = -(1f - 2f * (qx * qx + qy * qy))
    val len = max(hypot(fx, fz), 1e-4f)
    return fx / len to fz / len
}

/** Simple orbit camera for the 3D view. Returns screen x, y and depth, or null if behind. */
private class Orbit(val yaw: Float, val pitch: Float, val dist: Float, val c: FloatArray, val w: Float, val h: Float) {
    private val cy = cos(yaw); private val sy = sin(yaw); private val cp = cos(pitch); private val sp = sin(pitch)
    val f = min(w, h) * 0.9f
    fun project(x: Float, y: Float, z: Float, out: FloatArray): Boolean {
        val dx = x - c[0]; val dy = y - c[1]; val dz = z - c[2]
        val x1 = cy * dx + sy * dz
        val z1 = -sy * dx + cy * dz
        val y2 = cp * dy - sp * z1
        val z2 = sp * dy + cp * z1
        val depth = dist - z2
        if (depth < 0.05f) return false
        out[0] = w / 2 + f * x1 / depth
        out[1] = h / 2 - f * y2 / depth
        out[2] = depth
        return true
    }
}

/** A photo's spot and facing on the plan, already moved into the viewed scan's coordinates. */
private class PhotoSpot(val photoId: String, val x: Float, val y: Float, val z: Float, val fx: Float, val fz: Float)

/** A printed marker's spot, in the viewed scan's coordinates. */
private class MarkerSpot(val number: Int, val x: Float, val y: Float, val z: Float)

/** A scan linked to the viewed one through a shared marker, and how to move it into place. */
private class Linked(val scan: Scan, val t: YawTransform)

private fun photoSpots(scan: Scan, t: YawTransform): List<PhotoSpot> {
    val out = FloatArray(3)
    val c = cos(t.angle); val sn = sin(t.angle)
    return scan.photos.map { ph ->
        t.apply(ph.pose[0], ph.pose[1], ph.pose[2], out)
        val (fx, fz) = facing(ph)
        PhotoSpot(ph.photoId, out[0], out[1], out[2], c * fx + sn * fz, -sn * fx + c * fz)
    }
}

private fun markerSpots(scan: Scan, t: YawTransform): List<MarkerSpot> {
    val out = FloatArray(3)
    return scan.markers.map { m ->
        t.apply(m.pose[0], m.pose[1], m.pose[2], out)
        MarkerSpot(m.number, out[0], out[1], out[2])
    }
}

private fun movedPins(scan: Scan, t: YawTransform): List<Pin> {
    val out = FloatArray(3)
    return scan.pins.map { p ->
        t.apply(p.x, p.y, p.z, out)
        p.copy(x = out[0], y = out[1], z = out[2])
    }
}

private fun movedPoints(points: FloatArray, t: YawTransform): FloatArray {
    val out = FloatArray(3)
    val r = FloatArray(points.size)
    for (i in 0 until points.size / 3) {
        t.apply(points[i * 3], points[i * 3 + 1], points[i * 3 + 2], out)
        r[i * 3] = out[0]; r[i * 3 + 1] = out[1]; r[i * 3 + 2] = out[2]
    }
    return r
}

private val heightColors = intArrayOf(0xFF3D5AFE.toInt(), 0xFF00B0FF.toInt(), 0xFF00E5FF.toInt(), 0xFF64FFDA.toInt(), 0xFFB2FF59.toInt(), 0xFFFFEB3B.toInt())

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScanViewerScreen(
    scanStore: ScanStore,
    photoStore: PhotoStore,
    scanId: String,
    onBack: () -> Unit,
    onOpenPhoto: (String) -> Unit,
) {
    val density = LocalDensity.current
    val context = LocalContext.current
    var scan by remember { mutableStateOf<Scan?>(null) }
    var prep by remember { mutableStateOf<Prepared?>(null) }
    var mode by rememberSaveable { mutableStateOf(ViewMode.PLAN) }
    var addMode by remember { mutableStateOf(false) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf(false) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    // Plan view: screen = planOffset + (x, z) * planScale
    var planScale by remember { mutableFloatStateOf(0f) }
    var planOffset by remember { mutableStateOf(Offset.Zero) }
    var planAngle by remember { mutableFloatStateOf(0f) } // degrees, clockwise on screen
    var colorMode by rememberSaveable { mutableStateOf(true) }
    val splat = remember { SplatBuffer() }
    // 3D view. View choices (mode, linked, trim, colours) are saveable so they survive opening a photo.
    var yaw by remember { mutableFloatStateOf(0.6f) }
    var pitch by remember { mutableFloatStateOf(0.6f) }
    var dist by remember { mutableFloatStateOf(0f) }
    // Two-finger pan in 3D moves the point the camera orbits around (offset from the scan's centre).
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }
    var panZ by remember { mutableFloatStateOf(0f) }
    var ownPoints by remember { mutableStateOf<FloatArray?>(null) }
    var ownColors by remember { mutableStateOf<IntArray?>(null) }
    var skyBitmap by remember { mutableStateOf<Bitmap?>(null) } // Outdoor sky sphere (geo/Far.kt), when shown
    var linked by remember { mutableStateOf<List<Linked>>(emptyList()) }
    var showLinked by rememberSaveable { mutableStateOf(false) }
    var trim by rememberSaveable { mutableStateOf(true) }
    var exportMenu by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf(false) }
    var hasKeyframes by remember { mutableStateOf(false) }
    // Trained splats, drawn by OpenGL under the Canvas overlays in 3D (loaded when first shown).
    var showSplats by rememberSaveable { mutableStateOf(false) }
    var splatCloud by remember { mutableStateOf<SplatCloud?>(null) } // as trained
    var splatShown by remember { mutableStateOf<SplatCloud?>(null) }  // cropped like the points when Trimmed is on
    var splatHaze by remember { mutableStateOf<ByteArray?>(null) }    // haze score per splat of splatCloud (Haze.kt)
    var splatError by remember { mutableStateOf<String?>(null) }
    var splatLoaded by remember { mutableStateOf<List<Pair<String, YawTransform?>>?>(null) }
    val splatsDone = SplatJobs.statuses[scanId]?.state == SplatState.DONE
    val splatsReady = remember(splatsDone) { splatsDone && scanStore.splatsFile(scanId).exists() }
    val splatMode = showSplats && splatsReady
    val scope = rememberCoroutineScope()

    // A just-finished scan is refined in the background: shown as it is meanwhile (view-only), and
    // read again when that's done.
    val processing = AppState.processing[scanId]
    LaunchedEffect(scanId, processing) {
        if (processing == false) return@LaunchedEffect // its last saves are still queued
        // Normally read through the write queue, so earlier saves land first; while the scan is
        // being processed, straight away (its files are replaced whole, never half-written).
        suspend fun <T> read(block: () -> T): T =
            if (processing == true) withContext(Dispatchers.IO) { block() } else AppState.io.async { block() }.await()
        val (s, pts, all) = read { Triple(scanStore.load(scanId), scanStore.loadPoints(scanId), scanStore.list()) }
        ownColors = read { scanStore.loadColors(scanId) }
        hasKeyframes = read { scanStore.keyframes(scanId).size >= 3 }
        if (s == null) {
            onBack()
            return@LaunchedEffect
        }
        // Markers link scans only within the scan's group (markers are reused from site to site).
        val group = all.filter { it.groupId != null && it.groupId == s.groupId }
        val links = Align.link(group.associate { sc -> sc.id to sc.markers.associate { it.number to it.pose } }, scanId)
        linked = all.filter { it.id != scanId && it.id in links }.map { Linked(it, links.getValue(it.id)) }
        scan = s
        ownPoints = pts
    }

    val skyOn = scan?.sky == true
    LaunchedEffect(scanId, skyOn, processing) {
        skyBitmap = if (!skyOn) null else withContext(Dispatchers.IO) {
            scanStore.skyFile(scanId)?.let { BitmapFactory.decodeFile(it.path) }
        }
    }

    // Build the plan and 3D data: this scan, plus linked scans moved into place when shown.
    val flat = scan?.flat == true
    LaunchedEffect(ownPoints, showLinked, linked, trim, flat) {
        val own = ownPoints ?: return@LaunchedEffect
        val others = if (showLinked) linked else emptyList()
        val p = withContext(Dispatchers.Default) {
            val loaded = others.map { l ->
                AppState.io.async { scanStore.loadPoints(l.scan.id) to scanStore.loadColors(l.scan.id) }.await()
            }
            val parts = listOf(own) + loaded.mapIndexed { j, (pts, _) -> movedPoints(pts, others[j].t) }
            // Scans saved before colours were recorded count as uncoloured (0).
            val colorParts = listOf(ownColors) + loaded.map { it.second }
            val all = FloatArray(parts.sumOf { it.size })
            val allColors = if (colorParts.any { it != null }) IntArray(all.size / 3) else null
            var k = 0
            for ((j, part) in parts.withIndex()) {
                val cp = colorParts[j]
                if (allColors != null && cp != null && cp.size == part.size / 3) cp.copyInto(allColors, k / 3)
                part.copyInto(all, k); k += part.size
            }
            if (trim) {
                val keep = Trim.keep(all)
                val kept = keep.count { it }
                val pts = FloatArray(kept * 3)
                val cols = allColors?.let { IntArray(kept) }
                var m = 0
                for (i in keep.indices) {
                    if (!keep[i]) continue
                    if (cols != null && allColors != null) cols[m] = allColors[i]
                    pts[m * 3] = all[i * 3]; pts[m * 3 + 1] = all[i * 3 + 1]; pts[m * 3 + 2] = all[i * 3 + 2]
                    m++
                }
                prepareFlat(pts, cols, flat)
            } else {
                prepareFlat(all, allColors, flat)
            }
        }
        prep = p
        dist = p.radius * 2.5f
        panX = 0f; panY = 0f; panZ = 0f
        planAngle = p.wallAngle
        planScale = 0f // refit
    }

    val shown = if (showLinked) linked else emptyList()
    val photoList = remember(scan, shown) {
        val s = scan
        if (s == null) emptyList() else photoSpots(s, YawTransform.IDENTITY) + shown.flatMap { photoSpots(it.scan, it.t) }
    }
    val markerList = remember(scan, shown) {
        val s = scan
        if (s == null) emptyList() else markerSpots(s, YawTransform.IDENTITY) + shown.flatMap { markerSpots(it.scan, it.t) }
    }
    val otherPins = remember(shown) { shown.flatMap { movedPins(it.scan, it.t) } }

    /** False (with a note) while the scan is still being refined: changes would be overwritten. */
    fun editable(): Boolean {
        if (processing == null) return true
        Toast.makeText(context, "Still refining this scan; try again in a moment", Toast.LENGTH_SHORT).show()
        return false
    }

    fun update(s: Scan) {
        if (!editable()) return
        scan = s
        AppState.io.launch { scanStore.save(s) }
    }

    // Fit the plan to the screen once.
    LaunchedEffect(viewSize, prep, scan) {
        val p = prep ?: return@LaunchedEffect
        val s = scan ?: return@LaunchedEffect
        if (planScale != 0f || viewSize.width == 0) return@LaunchedEffect
        var x0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var z0 = Float.MAX_VALUE; var z1 = -Float.MAX_VALUE
        val a = Math.toRadians(planAngle.toDouble())
        val c = cos(a).toFloat(); val sn = sin(a).toFloat()
        fun include(x: Float, z: Float) {
            val rx = c * x - sn * z; val rz = sn * x + c * z
            x0 = min(x0, rx); x1 = max(x1, rx); z0 = min(z0, rz); z1 = max(z1, rz)
        }
        // Points: skip the farthest 2% each way, so a few stray points (a window, a reflection) don't shrink the room.
        val n = p.sample.size / 3
        if (n > 0) {
            val rxs = FloatArray(n) { c * p.sample[it * 3] - sn * p.sample[it * 3 + 2] }.also { it.sort() }
            val rzs = FloatArray(n) { sn * p.sample[it * 3] + c * p.sample[it * 3 + 2] }.also { it.sort() }
            x0 = percentile(rxs, 0.02f); x1 = percentile(rxs, 0.98f)
            z0 = percentile(rzs, 0.02f); z1 = percentile(rzs, 0.98f)
        }
        s.pins.forEach { include(it.x, it.z) }
        otherPins.forEach { include(it.x, it.z) }
        photoList.forEach { include(it.x, it.z) }
        markerList.forEach { include(it.x, it.z) }
        if (x0 > x1) { include(-2f, -2f); include(2f, 2f) }
        val spanX = max(x1 - x0, 0.5f)
        val spanZ = max(z1 - z0, 0.5f)
        planScale = min(viewSize.width / spanX, viewSize.height / spanZ) * 0.85f
        planOffset = Offset(viewSize.width / 2f - (x0 + x1) / 2f * planScale, viewSize.height / 2f - (z0 + z1) / 2f * planScale)
    }

    // This scan's splats, plus linked scans' (moved into place) when Linked is on and they have some.
    val splatSources = splatSources(scanStore, scanId, if (showLinked) linked else emptyList())
    LaunchedEffect(splatMode, splatsReady, splatSources) {
        if (!splatsReady) { splatCloud = null; splatLoaded = null } // redone or deleted: load again when shown
        if (!splatMode || splatLoaded == splatSources) return@LaunchedEffect
        splatError = null
        withContext(Dispatchers.IO) {
            runCatching {
                // Haze scores are worked out in each scan's own frame, before the move into place.
                val parts = splatSources.map { (id, t) ->
                    val c = SplatCloud.parse(scanStore.splatsFile(id).readBytes())
                    val haze = runCatching { scanStore.hazeScores(id, c) }.getOrNull() ?: ByteArray(c.count)
                    (if (t == null) c else c.moved(t)) to haze
                }
                val haze = ByteArray(parts.sumOf { it.second.size })
                var k = 0
                for ((_, h) in parts) { h.copyInto(haze, k); k += h.size }
                SplatCloud.join(parts.map { it.first }) to haze
            }
        }
            .onSuccess { (cloud, haze) -> splatHaze = haze; splatCloud = cloud; splatLoaded = splatSources }
            .onFailure { splatError = "Couldn't open the splats: ${it.message}" }
    }

    // Trimmed also crops the splats: only those whose 25 cm cube holds shown (trimmed) points stay.
    // That drops the haze trained outside the room and floaters in empty space (9% of scan 8's splats).
    // Clear haze hides splats in space the camera saw through, as far as the slider says (Haze.kt).
    val hazeLevel = scan?.haze ?: 0
    LaunchedEffect(splatCloud, splatHaze, trim, prep, hazeLevel) {
        val raw = splatCloud
        val shown = prep?.points?.takeIf { trim }
        val haze = splatHaze?.takeIf { it.size == raw?.count && hazeLevel > 0 }
        splatShown = if (raw == null || (shown == null && haze == null)) raw
        else withContext(Dispatchers.Default) {
            val region = shown?.let { Trim.region(it, margin = 0) }
            val limit = Haze.threshold(hazeLevel)
            raw.select { i ->
                (haze == null || haze[i] < limit) &&
                    (region == null || region.contains(raw.centers[i * 3], raw.centers[i * 3 + 1], raw.centers[i * 3 + 2]))
            }
        }
    }

    BackHandler { if (selectedId != null) selectedId = null else onBack() }

    val s = scan
    val p = prep
    val selected = s?.pins?.firstOrNull { it.id == selectedId }
    val planCos = cos(Math.toRadians(planAngle.toDouble())).toFloat()
    val planSin = sin(Math.toRadians(planAngle.toDouble())).toFloat()
    /** Plan view: floor (x, z) to screen. */
    fun planToScreen(x: Float, z: Float) =
        Offset(planOffset.x + (planCos * x - planSin * z) * planScale, planOffset.y + (planSin * x + planCos * z) * planScale)

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
            TextButton(onClick = { renaming = true }, modifier = Modifier.weight(1f)) {
                Column {
                    Text(s?.name ?: "", color = Color.White, maxLines = 1, style = MaterialTheme.typography.titleMedium)
                    if (processing != null) Text("Refining…", color = Ui.Muted, style = MaterialTheme.typography.bodySmall)
                }
            }
            IconButton(onClick = { options = true }) { Icon(Icons.Filled.Tune, "View options", tint = Color.White) }
            Box {
                IconButton(onClick = { exportMenu = true }) { Icon(Icons.Filled.Share, "Share or export", tint = Color.White) }
                DropdownMenu(expanded = exportMenu, onDismissRequest = { exportMenu = false }) {
                    // Each export can be shared (Android share menu) or saved to Download/Memap.
                    fun export(save: Boolean, mime: String, title: String, make: () -> File) {
                        exportMenu = false
                        if (!editable()) return
                        scope.launch {
                            Toast.makeText(context, "Preparing…", Toast.LENGTH_SHORT).show()
                            val result = AppState.io.async {
                                runCatching { make().also { if (save) saveToDownloads(context, it, mime) } }
                            }.await()
                            result.onSuccess {
                                if (save) Toast.makeText(context, "Saved to Download/Memap/${it.name}", Toast.LENGTH_LONG).show()
                                else shareFile(context, it, mime, title)
                            }.onFailure { Toast.makeText(context, "Couldn't export: ${it.message}", Toast.LENGTH_LONG).show() }
                        }
                    }
                    fun html(save: Boolean) {
                        val cur = s ?: return
                        val pr = p ?: return
                        val pins = otherPins + cur.pins
                        val photos = photoList
                        val markers = markerList
                        val angle = planAngle
                        // Trained splats go in too, cropped like the view when Trimmed is on.
                        val sources = if (splatsReady) splatSources else emptyList()
                        val cropTo = pr.points.takeIf { trim }
                        export(save, "text/html", "Share 3D view") {
                            val packed = if (sources.isEmpty()) null else runCatching {
                                SplatPack.pack(
                                    sources.map { (id, t) -> scanStore.splatsFile(id).readBytes() to t },
                                    cropTo?.let { Trim.region(it, margin = 0)::contains },
                                )
                            }.getOrNull()
                            writeHtmlViewer(context, photoStore, cur.name, pr, pins, markers, photos, angle, packed, scanStore.skyFile(cur.id)?.readBytes())
                        }
                    }
                    fun zip(save: Boolean) {
                        val cur = s ?: return
                        export(save, "application/zip", "Export scan") {
                            File(sharedDir(context), "Memap_${safeName(cur.name)}.zip").also { out ->
                                out.outputStream().use { scanStore.exportZip(cur.id, it) { id -> markedJpeg(photoStore, id) } }
                            }
                        }
                    }
                    DropdownMenuItem(text = { Text("Share 3D view (opens in any browser)") }, onClick = { html(save = false) })
                    DropdownMenuItem(text = { Text("Save 3D view to Downloads") }, onClick = { html(save = true) })
                    DropdownMenuItem(text = { Text("Share raw scan data (zip)") }, onClick = { zip(save = false) })
                    DropdownMenuItem(text = { Text("Save raw scan data to Downloads") }, onClick = { zip(save = true) })
                }
            }
        }

        // One switch for the three ways of looking. Splats is there for scans with keyframes; until
        // they're trained, tapping it opens the options sheet, where Make splats and progress live.
        val splatStatus = SplatJobs.statuses[scanId]
        val training = splatStatus?.state == SplatState.TRAINING || splatStatus?.state == SplatState.QUEUED ||
            splatStatus?.state == SplatState.PAUSED
        val views = if (hasKeyframes) 3 else 2
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)) {
            SegmentedButton(
                selected = mode == ViewMode.PLAN,
                onClick = { mode = ViewMode.PLAN },
                shape = SegmentedButtonDefaults.itemShape(0, views),
            ) { Text("Plan") }
            SegmentedButton(
                selected = mode == ViewMode.THREE_D && !splatMode,
                onClick = { mode = ViewMode.THREE_D; showSplats = false },
                shape = SegmentedButtonDefaults.itemShape(1, views),
            ) { Text("Points") }
            if (hasKeyframes) {
                SegmentedButton(
                    selected = mode == ViewMode.THREE_D && splatMode,
                    onClick = {
                        if (splatsReady) { mode = ViewMode.THREE_D; showSplats = true } else options = true
                    },
                    shape = SegmentedButtonDefaults.itemShape(2, views),
                    icon = {
                        if (training && splatStatus != null) {
                            CircularProgressIndicator(progress = { splatStatus.fraction }, Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else SegmentedButtonDefaults.Icon(mode == ViewMode.THREE_D && splatMode)
                    },
                ) {
                    Text(
                        if (training && splatStatus != null) "Splats ${(splatStatus.fraction * 100).toInt()}%" else "Splats",
                        color = if (splatsReady || training) Color.Unspecified else Ui.Muted,
                        maxLines = 1,
                    )
                }
            }
        }

        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            if (s != null && p != null) {
                val tapR = with(density) { 24.dp.toPx() }
                if (mode == ViewMode.THREE_D && splatMode) {
                    val cam = OrbitCamera(yaw, pitch, dist, floatArrayOf(p.center[0] + panX, p.center[1] + panY, p.center[2] + panZ))
                    val cloud = splatShown
                    AndroidView(
                        factory = { SplatGlView(it) },
                        update = { it.show(cloud, cam, skyBitmap) },
                        onRelease = { it.release() },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Canvas(
                    Modifier
                        .fillMaxSize()
                        .onSizeChanged { viewSize = it }
                        .pointerInput(mode) {
                            detectTransformWithCount { centroid, pan, zoom, rotation, fingers ->
                                if (mode == ViewMode.PLAN) {
                                    // Twist with two fingers to turn the plan about the fingers.
                                    val r = Math.toRadians(rotation.toDouble())
                                    val rc = cos(r).toFloat(); val rs = sin(r).toFloat()
                                    val ox = planOffset.x - centroid.x; val oy = planOffset.y - centroid.y
                                    val turned = Offset(centroid.x + rc * ox - rs * oy, centroid.y + rs * ox + rc * oy)
                                    planAngle += rotation
                                    val ns = (planScale * zoom).coerceIn(5f, 5000f)
                                    val z = ns / planScale
                                    planOffset = Offset(centroid.x - (centroid.x - turned.x) * z + pan.x, centroid.y - (centroid.y - turned.y) * z + pan.y)
                                    planScale = ns
                                } else if (fingers >= 2) {
                                    // Two fingers: drag the scene along the screen, pinch to zoom.
                                    val k = dist / (min(size.width, size.height) * 0.9f)
                                    val cy = cos(yaw); val sy = sin(yaw); val cp = cos(pitch); val sp = sin(pitch)
                                    // Screen-right and screen-up directions in world space (see Orbit).
                                    panX -= (cy * pan.x - sp * sy * pan.y) * k
                                    panY -= (-cp * pan.y) * k
                                    panZ -= (sy * pan.x + sp * cy * pan.y) * k
                                    dist = (dist / zoom).coerceIn(0.3f, 500f)
                                } else {
                                    yaw += pan.x * 0.008f
                                    pitch = (pitch + pan.y * 0.008f).coerceIn(-1.5f, 1.5f)
                                }
                            }
                        }
                        .pointerInput(mode, addMode) {
                            detectTapGestures { tap ->
                                val cur = scan ?: return@detectTapGestures
                                val w = size.width.toFloat()
                                val h = size.height.toFloat()
                                val o = Orbit(yaw, pitch, dist, floatArrayOf(p.center[0] + panX, p.center[1] + panY, p.center[2] + panZ), w, h)
                                val tmp = FloatArray(3)
                                fun screenOf(x: Float, y: Float, z: Float): Offset? =
                                    if (mode == ViewMode.PLAN) planToScreen(x, z)
                                    else if (o.project(x, y, z, tmp)) Offset(tmp[0], tmp[1]) else null

                                // Adding a pin in 3D: snap to the nearest point under the finger.
                                if (mode == ViewMode.THREE_D && addMode) {
                                    var best = -1
                                    var bestD = tapR
                                    for (j in 0 until p.sample.size / 3) {
                                        if (!o.project(p.sample[j * 3], p.sample[j * 3 + 1], p.sample[j * 3 + 2], tmp)) continue
                                        val d = hypot(tmp[0] - tap.x, tmp[1] - tap.y)
                                        if (d < bestD) { bestD = d; best = j }
                                    }
                                    if (best >= 0) {
                                        val pin = Pin(
                                            x = p.sample[best * 3], y = p.sample[best * 3 + 1], z = p.sample[best * 3 + 2],
                                            color = context.getSharedPreferences("editor", 0).getInt("pinColor", palette[2]),
                                        )
                                        update(cur.copy(pins = cur.pins + pin))
                                        selectedId = pin.id
                                        addMode = false
                                    }
                                    return@detectTapGestures
                                }
                                val pinHit = cur.pins.minByOrNull { pin ->
                                    screenOf(pin.x, pin.y, pin.z)?.let { (it - tap).getDistance() } ?: Float.MAX_VALUE
                                }?.takeIf { pin -> screenOf(pin.x, pin.y, pin.z)?.let { (it - tap).getDistance() < tapR } == true }
                                if (pinHit != null) { selectedId = pinHit.id; return@detectTapGestures }
                                val photoHit = photoList.firstOrNull { ph ->
                                    screenOf(ph.x, ph.y, ph.z)?.let { (it - tap).getDistance() < tapR } == true
                                }
                                if (photoHit != null) { onOpenPhoto(photoHit.photoId); return@detectTapGestures }
                                selectedId = null
                            }
                        }
                ) {
                    val nc = drawContext.canvas.nativeCanvas
                    val dp = density.density
                    if (mode == ViewMode.PLAN) {
                        if (planScale == 0f) return@Canvas
                        p.plan?.let { pl ->
                            // Draw in floor metres, turned and scaled like planToScreen.
                            nc.save()
                            nc.translate(planOffset.x, planOffset.y)
                            nc.rotate(planAngle)
                            nc.scale(planScale, planScale)
                            nc.drawBitmap(pl.bmp, null, RectF(pl.minX, pl.minZ, pl.minX + pl.bmp.width * pl.cell, pl.minZ + pl.bmp.height * pl.cell), planPaint)
                            nc.restore()
                        }
                        for (m in markerList) {
                            val at = planToScreen(m.x, m.z)
                            drawMarker(nc, at.x, at.y, m.number, dp)
                        }
                        for (ph in photoList) {
                            val at = planToScreen(ph.x, ph.z)
                            drawPhotoMarker(nc, at.x, at.y, planCos * ph.fx - planSin * ph.fz, planSin * ph.fx + planCos * ph.fz, dp)
                        }
                        for (pin in otherPins + s.pins) {
                            val at = planToScreen(pin.x, pin.z)
                            drawPin(nc, at.x, at.y, pin, pin.id == selectedId, dp)
                        }
                    } else {
                        val o = Orbit(yaw, pitch, dist, floatArrayOf(p.center[0] + panX, p.center[1] + panY, p.center[2] + panZ), size.width, size.height)
                        val tmp = FloatArray(3)
                        if (splatMode) {
                            // The splats are drawn underneath by SplatGlView; only the overlays go here.
                        } else if (colorMode && p.sampleColors != null) {
                            drawColored(nc, p.sample, p.sampleColors, o, size.width.toInt(), size.height.toInt(), splat, skyBitmap)
                        } else {
                            val bins = Array(heightColors.size) { FloatArray(p.sample.size / 3 * 2) }
                            val lens = IntArray(heightColors.size)
                            val span = max(p.ceilY - p.floorY, 0.5f)
                            for (j in 0 until p.sample.size / 3) {
                                val y = p.sample[j * 3 + 1]
                                if (!o.project(p.sample[j * 3], y, p.sample[j * 3 + 2], tmp)) continue
                                val b = (((y - p.floorY) / span) * heightColors.size).toInt().coerceIn(0, heightColors.size - 1)
                                bins[b][lens[b]++] = tmp[0]
                                bins[b][lens[b]++] = tmp[1]
                            }
                            val paint = Paint().apply { strokeWidth = 2.5f * dp; strokeCap = Paint.Cap.SQUARE }
                            for (b in bins.indices) {
                                paint.color = heightColors[b]
                                nc.drawPoints(bins[b], 0, lens[b], paint)
                            }
                        }
                        for (m in markerList) {
                            if (o.project(m.x, m.y, m.z, tmp)) drawMarker(nc, tmp[0], tmp[1], m.number, dp)
                        }
                        for (ph in photoList) {
                            if (o.project(ph.x, ph.y, ph.z, tmp)) drawPhotoMarker(nc, tmp[0], tmp[1], 0f, 0f, dp)
                        }
                        for (pin in otherPins + s.pins) {
                            if (o.project(pin.x, pin.y, pin.z, tmp)) drawPin(nc, tmp[0], tmp[1], pin, pin.id == selectedId, dp)
                        }
                    }
                }
                if (p.sample.isEmpty()) {
                    Text("No points were recorded in this scan.", color = Ui.Muted, modifier = Modifier.align(Alignment.Center))
                }
                if (mode == ViewMode.THREE_D && splatMode && splatShown == null) {
                    Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                        if (splatError == null) CircularProgressIndicator(Modifier.size(32.dp))
                        Text(splatError ?: "Loading splats…", color = Ui.Muted, modifier = Modifier.padding(top = 8.dp))
                    }
                }
                if (mode == ViewMode.THREE_D && selected == null) {
                    FilterChip(
                        selected = addMode,
                        onClick = { addMode = !addMode },
                        label = { Text(if (addMode) "Tap a point to pin it" else "Add pin") },
                        modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
                    )
                }
            }
        }

        if (s != null && selected != null) {
            PinPanel(
                pin = selected,
                onChange = { np ->
                    update(s.copy(pins = s.pins.map { if (it.id == np.id) np else it }))
                    context.getSharedPreferences("editor", 0).edit().putInt("pinColor", np.color).apply()
                },
                onDelete = {
                    update(s.copy(pins = s.pins.filter { it.id != selected.id }))
                    selectedId = null
                },
                onDone = { selectedId = null },
            )
        }
    }

    if (options && s != null) {
        // Everything that changes how the scan is shown, off the picture.
        ModalBottomSheet(onDismissRequest = { options = false }) {
            Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
                if (s.loops >= 0 || s.driftCm >= 0f) {
                    Text(
                        if (s.loops >= 0) {
                            "Refined when finished: ${s.loops} links to places seen again" +
                                (if (s.markerLinks > 0) ", ${s.markerLinks} marker visits" else "") +
                                "; moved up to ${"%.1f".format(s.driftCm.coerceAtLeast(0f))} cm"
                        } else "Drift corrected at markers: up to ${"%.1f".format(s.driftCm)} cm",
                        color = Ui.Muted,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                    )
                }
                if (s.cleaned >= 0) {
                    Text(
                        "Cleaned when finished: ${s.cleaned} noisy points removed",
                        color = Ui.Muted,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                    )
                }
                if (s.fusedPoints > 0) {
                    OptionRow(
                        "Depth fusion (TSDF)",
                        "Smoother surfaces blended from every depth frame (${s.fusedPoints} points). Off: the captured points. Splats made or redone use the same choice",
                        s.useFused,
                    ) {
                        update(s.copy(useFused = it))
                        // Read again through the write queue, after the switch is saved.
                        scope.launch {
                            val (pts, cols) = AppState.io.async { scanStore.loadPoints(s.id) to scanStore.loadColors(s.id) }.await()
                            ownColors = cols
                            ownPoints = pts
                        }
                    }
                }
                if (s.fuzzyPoints > 0 && s.useFused) {
                    OptionRow(
                        "Far fill",
                        "Rougher surface from farther, less sure depth where the sharp points have nothing (${s.fuzzyPoints} points, drawn bigger). Splats made or redone use the same choice",
                        s.farFill,
                    ) {
                        update(s.copy(farFill = it))
                        scope.launch {
                            val (pts, cols) = AppState.io.async { scanStore.loadPoints(s.id) to scanStore.loadColors(s.id) }.await()
                            ownColors = cols
                            ownPoints = pts
                        }
                    }
                }
                if (s.outdoor && scanStore.hasSky(s.id)) {
                    OptionRow("Sky", "Picture of the sky and far surroundings behind the 3D view and in the shared 3D view", s.sky) { update(s.copy(sky = it)) }
                }
                OptionRow("Trim outliers", "Hide stray points away from the room", trim) { trim = it }
                OptionRow(
                    "Flat surfaces",
                    "Only walls, floor and ceiling, snapped flat. Splats made (or redone) after this train from them",
                    s.flat,
                ) { update(s.copy(flat = it)) }
                if (p?.sampleColors != null) {
                    OptionRow("Camera colours", "Off: colour points by height", colorMode) { colorMode = it }
                }
                if (linked.isNotEmpty()) {
                    OptionRow("Linked scans (${linked.size})", "Show scans that share markers with this one", showLinked) { showLinked = it }
                }
                if (hasKeyframes) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    SplatBar(s.id, s.name)
                    if (splatsReady) HazeSlider(s.haze) { update(s.copy(haze = it)) }
                }
            }
        }
    }

    if (renaming && s != null) {
        var name by remember { mutableStateOf(s.name) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Name this scan") },
            text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    if (name.isNotBlank()) update(s.copy(name = name.trim()))
                    renaming = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renaming = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun OptionRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = Ui.Muted)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** Clear haze: 0 = off, then stronger to the right (hides splats seen through by fewer frames). */
@Composable
private fun HazeSlider(level: Int, onChange: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Clear haze", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(if (level == 0) "Off" else "$level of ${Haze.LEVELS}", style = MaterialTheme.typography.bodyMedium, color = Ui.Muted)
        }
        Text("Hide splats floating where the camera saw through to a wall", style = MaterialTheme.typography.bodySmall, color = Ui.Muted)
        Slider(
            value = level.toFloat(),
            onValueChange = { val v = it.roundToInt(); if (v != level) onChange(v) },
            valueRange = 0f..Haze.LEVELS.toFloat(),
            steps = Haze.LEVELS - 1,
        )
    }
}

private val pinFill = Paint(Paint.ANTI_ALIAS_FLAG)
private val pinEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = android.graphics.Color.WHITE }
private val labelFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
private val labelHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    typeface = Typeface.DEFAULT_BOLD; style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND
}

private fun drawPin(nc: android.graphics.Canvas, x: Float, y: Float, pin: Pin, selected: Boolean, dp: Float) {
    pinFill.color = pin.color
    pinEdge.strokeWidth = (if (selected) 3.5f else 2f) * dp
    pinEdge.color = if (selected) android.graphics.Color.YELLOW else android.graphics.Color.WHITE
    nc.drawCircle(x, y, 8f * dp, pinFill)
    nc.drawCircle(x, y, 8f * dp, pinEdge)
    val label = pinLabel(pin)
    if (label.isEmpty()) return
    labelFill.textSize = 13f * dp
    labelHalo.textSize = 13f * dp
    labelHalo.strokeWidth = 3f * dp
    labelFill.color = pin.color
    labelHalo.color = MarkRenderer.haloColor(pin.color)
    nc.drawText(label, x + 12f * dp, y + 4f * dp, labelHalo)
    nc.drawText(label, x + 12f * dp, y + 4f * dp, labelFill)
}

/** An orange square with the marker number. */
private fun drawMarker(nc: android.graphics.Canvas, x: Float, y: Float, number: Int, dp: Float) {
    val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ArRenderer.MARKER_COLOR }
    val h = 9f * dp
    nc.drawRect(x - h, y - h, x + h, y + h, p)
    p.color = android.graphics.Color.BLACK
    p.textSize = 12f * dp
    p.typeface = Typeface.DEFAULT_BOLD
    p.textAlign = Paint.Align.CENTER
    nc.drawText(number.toString(), x, y + 4f * dp, p)
}

/** A camera badge for a photo, with a short line showing which way it faced (plan view). */
private fun drawPhotoMarker(nc: android.graphics.Canvas, x: Float, y: Float, fx: Float, fz: Float, dp: Float) {
    val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; strokeWidth = 3f * dp }
    if (fx != 0f || fz != 0f) nc.drawLine(x, y, x + fx * 24f * dp, y + fz * 24f * dp, p)
    nc.drawRoundRect(x - 11f * dp, y - 9f * dp, x + 11f * dp, y + 9f * dp, 4f * dp, 4f * dp, p)
    p.color = android.graphics.Color.BLACK
    nc.drawRoundRect(x - 8f * dp, y - 4.5f * dp, x + 8f * dp, y + 6.5f * dp, 2f * dp, 2f * dp, p) // body
    nc.drawRect(x - 3.5f * dp, y - 7f * dp, x + 3.5f * dp, y - 4f * dp, p)                          // top bump
    p.color = android.graphics.Color.WHITE
    nc.drawCircle(x, y + 1f * dp, 3.5f * dp, p)                                                    // lens
    p.color = android.graphics.Color.BLACK
    nc.drawCircle(x, y + 1f * dp, 2f * dp, p)
}

/** Reused pixel and depth buffers for [drawColored]. */
private class SplatBuffer {
    var w = 0
    var h = 0
    var pix = IntArray(0)
    var depth = FloatArray(0)
    var bmp: Bitmap? = null
    var skyFrom: Bitmap? = null
    var skyPx = IntArray(0)
}

private val splatPaint = Paint()
private val planPaint = Paint(Paint.FILTER_BITMAP_FLAG)

/**
 * Draws the points in their camera colours as small squares sized to the 4 cm cells they stand for,
 * nearest in front, at half the screen resolution. Uncoloured points are grey. Fuzzy-layer points
 * (Far.isFuzzy) stand for 8 cm cells and are drawn at 10 cm. With a [sky] picture, it fills the
 * background (looked up per 4×4 block of half-resolution pixels; it is blurry anyway).
 */
private fun drawColored(nc: android.graphics.Canvas, sample: FloatArray, colors: IntArray, o: Orbit, w: Int, h: Int, buf: SplatBuffer, sky: Bitmap?) {
    val sw = max(1, w / 2)
    val sh = max(1, h / 2)
    if (buf.w != sw || buf.h != sh) {
        buf.w = sw; buf.h = sh
        buf.pix = IntArray(sw * sh)
        buf.depth = FloatArray(sw * sh)
        buf.bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
    }
    val pix = buf.pix
    val depth = buf.depth
    pix.fill(0)
    depth.fill(Float.MAX_VALUE)
    if (sky != null) drawSky(pix, sw, sh, o, sky, buf)
    val tmp = FloatArray(3)
    val cellPx = o.f * 0.04f / 2f // 4 cm at 1 m, in half-resolution pixels
    for (j in 0 until sample.size / 3) {
        if (!o.project(sample[j * 3], sample[j * 3 + 1], sample[j * 3 + 2], tmp)) continue
        val d = tmp[2]
        val soft = Far.isFuzzy(colors[j])
        val r = if (soft) (cellPx * 2.5f / d / 2f).toInt().coerceIn(0, 10) else (cellPx / d / 2f).toInt().coerceIn(0, 4)
        val cx = (tmp[0] / 2f).toInt()
        val cy = (tmp[1] / 2f).toInt()
        val col = colors[j].takeIf { it != 0 }?.let { it or (0xFF shl 24) } ?: 0xFF808080.toInt()
        for (yy in max(0, cy - r)..min(sh - 1, cy + r)) {
            val row = yy * sw
            for (xx in max(0, cx - r)..min(sw - 1, cx + r)) {
                if (d < depth[row + xx]) {
                    depth[row + xx] = d
                    pix[row + xx] = col
                }
            }
        }
    }
    val bmp = buf.bmp ?: return
    bmp.setPixels(pix, 0, sw, 0, 0, sw, sh)
    nc.drawBitmap(bmp, null, android.graphics.Rect(0, 0, w, h), splatPaint)
}

/**
 * Fills [pix] (half-resolution, [sw] × [sh]) with the sky: each pixel's view ray (the inverse of
 * [Orbit.project]) looked up in the equirectangular picture as geo/Far.kt skyBin.
 */
private fun drawSky(pix: IntArray, sw: Int, sh: Int, o: Orbit, sky: Bitmap, buf: SplatBuffer) {
    if (buf.skyFrom !== sky) {
        buf.skyPx = IntArray(sky.width * sky.height).also { sky.getPixels(it, 0, sky.width, 0, 0, sky.width, sky.height) }
        buf.skyFrom = sky
    }
    val px = buf.skyPx
    val tw = sky.width; val th = sky.height
    val cy = cos(o.yaw); val sy = sin(o.yaw); val cp = cos(o.pitch); val sp = sin(o.pitch)
    val f = o.f / 2f // half-resolution pixels
    val block = 4
    var by = 0
    while (by < sh) {
        var bx = 0
        while (bx < sw) {
            // Camera ray (x right, y up, looking down -z), turned back into the world.
            val x1 = (bx + block / 2f - sw / 2f) / f
            val y2 = -(by + block / 2f - sh / 2f) / f
            val z2 = -1f
            val dy = cp * y2 + sp * z2
            val z1 = -sp * y2 + cp * z2
            val dx = cy * x1 - sy * z1
            val dz = sy * x1 + cy * z1
            val len = sqrt(dx * dx + dy * dy + dz * dz)
            val lon = atan2(dx, -dz)
            val lat = asin((dy / len).coerceIn(-1f, 1f))
            val u = ((lon / (2 * PI.toFloat()) + 0.5f) * tw).toInt().coerceIn(0, tw - 1)
            val v = ((0.5f - lat / PI.toFloat()) * th).toInt().coerceIn(0, th - 1)
            val c = px[v * tw + u]
            for (yy in by until min(sh, by + block)) for (xx in bx until min(sw, bx + block)) pix[yy * sw + xx] = c
            bx += block
        }
        by += block
    }
}

private fun sharedDir(context: Context): File =
    File(context.cacheDir, "shared").apply { mkdirs(); listFiles()?.forEach { it.delete() } }

private fun safeName(name: String) =
    name.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().replace(' ', '_').ifEmpty { "scan" }

/** Copies [file] into the phone's Download/Memap folder (visible in the Files app). */
private fun saveToDownloads(context: Context, file: File, mime: String) {
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, file.name)
        put(MediaStore.Downloads.MIME_TYPE, mime)
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Memap")
        put(MediaStore.Downloads.IS_PENDING, 1)
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Downloads refused the file")
    try {
        resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } ?: error("Couldn't write to Downloads")
        resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
    } catch (e: Exception) {
        resolver.delete(uri, null, null)
        throw e
    }
}

private fun shareFile(context: Context, file: File, mime: String, title: String) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, title))
}

/** A photo with its marks drawn on, at up to 1600 px, as JPEG (for the HTML view and the zip). */
private fun markedJpeg(photoStore: PhotoStore, photoId: String): ByteArray? =
    photoStore.load(photoId)?.let { doc ->
        val full = photoStore.renderMarked(doc)
        val k = min(1f, 1600f / max(full.width, full.height))
        val small = if (k < 1f) Bitmap.createScaledBitmap(full, (full.width * k).toInt(), (full.height * k).toInt(), true) else full
        val bytes = java.io.ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        if (small !== full) small.recycle()
        full.recycle()
        bytes
    }

/**
 * Writes a one-file 3D viewer of what the viewer shows (trimmed points, linked scans if shown,
 * pins, markers and the marked photos at up to 1600 px). Call off the main thread.
 */
private fun writeHtmlViewer(
    context: Context,
    photoStore: PhotoStore,
    name: String,
    p: Prepared,
    pins: List<Pin>,
    markers: List<MarkerSpot>,
    photos: List<PhotoSpot>,
    planAngle: Float,
    splats: PackedSplats?,
    sky: ByteArray?,
): File {
    val template = context.assets.open("viewer/viewer.html").bufferedReader().use { it.readText() }
    fun asset(path: String) = context.assets.open(path).bufferedReader().use { it.readText() }
    val photoData = photos.map { ph -> ExportPhoto(ph.x, ph.y, ph.z, markedJpeg(photoStore, ph.photoId)) }
    val html = HtmlExport.build(
        template, name, p.points, p.colors,
        pins.map { ExportPin(it.x, it.y, it.z, pinLabel(it), it.color) },
        markers.map { ExportMarker(it.number, it.x, it.y, it.z) },
        photoData,
        planAngle,
        splats,
        if (splats != null) asset("splat/splat.vert") else "",
        if (splats != null) asset("splat/splat.frag") else "",
        sky,
    )
    val out = File(sharedDir(context), "Memap_${safeName(name)}_3D.html")
    out.writeText(html)
    return out
}

/**
 * Like Compose's detectTransformGestures, but also reports how many fingers are down, so the 3D view
 * can rotate with one finger and pan with two. Waits for the touch slop first, so taps still work.
 */
private suspend fun PointerInputScope.detectTransformWithCount(
    onGesture: (centroid: Offset, pan: Offset, zoom: Float, rotation: Float, fingers: Int) -> Unit,
) {
    awaitEachGesture {
        var pastSlop = false
        var panSum = Offset.Zero
        var zoomSum = 1f
        val slop = viewConfiguration.touchSlop
        awaitFirstDown(requireUnconsumed = false)
        do {
            val event = awaitPointerEvent()
            if (event.changes.any { it.isConsumed }) break
            val fingers = event.changes.count { it.pressed }
            val zoom = event.calculateZoom()
            val pan = event.calculatePan()
            val rotation = event.calculateRotation()
            if (!pastSlop) {
                panSum += pan
                zoomSum *= zoom
                val centroidSize = event.calculateCentroidSize(useCurrent = false)
                if (panSum.getDistance() > slop || abs(1 - zoomSum) * centroidSize > slop) pastSlop = true
            }
            if (pastSlop) {
                val centroid = event.calculateCentroid(useCurrent = false)
                if (zoom != 1f || pan != Offset.Zero || rotation != 0f) onGesture(centroid, pan, zoom, rotation, fingers)
                event.changes.forEach { if (it.positionChanged()) it.consume() }
            }
        } while (event.changes.any { it.pressed })
    }
}

/**
 * Scans whose splats the 3D view shows: [scanId] (no move), then each linked scan that has finished
 * splats, with its move into place. Same list (equal) while nothing changes, so it can key loading.
 */
@Composable
private fun splatSources(scanStore: ScanStore, scanId: String, linked: List<Linked>): List<Pair<String, YawTransform?>> {
    val done = linked.filter { SplatJobs.statuses[it.scan.id]?.state == SplatState.DONE }
    return remember(scanId, done.map { it.scan.id to it.t }) {
        listOf<Pair<String, YawTransform?>>(scanId to null) +
            done.filter { scanStore.splatsFile(it.scan.id).exists() }.map { it.scan.id to it.t }
    }
}
