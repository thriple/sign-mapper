package com.signmapper.app.map

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private enum class ViewMode { PLAN, THREE_D }

/** What the viewer needs, prepared once off the main thread. */
private class Prepared(
    val plan: PlanRaster?,
    val sample: FloatArray,     // up to ~60k points, x y z triples, for the 3D view
    val floorY: Float,
    val ceilY: Float,
    val center: FloatArray,     // x y z
    val radius: Float,
)

/** Top-down picture of the scan: one pixel per cell, brighter where more points fell. */
private class PlanRaster(val bmp: Bitmap, val minX: Float, val minZ: Float, val cell: Float)

private fun percentile(sorted: FloatArray, p: Float) = sorted[((sorted.size - 1) * p).toInt()]

private fun prepare(points: FloatArray): Prepared {
    val n = points.size / 3
    if (n == 0) return Prepared(null, FloatArray(0), 0f, 2.5f, floatArrayOf(0f, 0f, 0f), 3f)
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
    val cell = max(0.03f, max(maxX - minX, maxZ - minZ) / 1500f)
    val w = ((maxX - minX) / cell).toInt() + 1
    val h = ((maxZ - minZ) / cell).toInt() + 1
    val counts = IntArray(w * h)
    for (i in 0 until n) {
        val y = points[i * 3 + 1]
        if (y < lo || y > hi) continue
        val cx = ((points[i * 3] - minX) / cell).toInt()
        val cz = ((points[i * 3 + 2] - minZ) / cell).toInt()
        counts[cz * w + cx]++
    }
    val px = IntArray(w * h) { i ->
        val c = counts[i]
        if (c == 0) 0 else (min(255, 90 + c * 45) shl 24) or 0xE0F7FA
    }
    val plan = PlanRaster(Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888), minX, minZ, cell)

    val stride = max(1, n / 60_000)
    val sample = FloatArray(((n + stride - 1) / stride) * 3)
    var k = 0
    var i = 0
    while (i < n) {
        sample[k++] = points[i * 3]; sample[k++] = points[i * 3 + 1]; sample[k++] = points[i * 3 + 2]
        i += stride
    }
    val c = floatArrayOf((sx / n).toFloat(), (sy / n).toFloat(), (sz / n).toFloat())
    var r = 0f
    for (j in 0 until k / 3) {
        r = max(r, hypot(hypot(sample[j * 3] - c[0], sample[j * 3 + 1] - c[1]), sample[j * 3 + 2] - c[2]))
    }
    return Prepared(plan, sample.copyOf(k), floorY, ceilY, c, max(r, 1f))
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
    private val f = min(w, h) * 0.9f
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

@Composable
fun ScanViewerScreen(scanStore: ScanStore, scanId: String, onBack: () -> Unit, onOpenPhoto: (String) -> Unit) {
    val density = LocalDensity.current
    val context = LocalContext.current
    var scan by remember { mutableStateOf<Scan?>(null) }
    var prep by remember { mutableStateOf<Prepared?>(null) }
    var mode by remember { mutableStateOf(ViewMode.PLAN) }
    var addMode by remember { mutableStateOf(false) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf(false) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    // Plan view: screen = planOffset + (x, z) * planScale
    var planScale by remember { mutableFloatStateOf(0f) }
    var planOffset by remember { mutableStateOf(Offset.Zero) }
    // 3D view
    var yaw by remember { mutableFloatStateOf(0.6f) }
    var pitch by remember { mutableFloatStateOf(0.6f) }
    var dist by remember { mutableFloatStateOf(0f) }
    var ownPoints by remember { mutableStateOf<FloatArray?>(null) }
    var linked by remember { mutableStateOf<List<Linked>>(emptyList()) }
    var showLinked by remember { mutableStateOf(false) }

    LaunchedEffect(scanId) {
        // Read through the write queue, so a scan that was just finished is fully saved first.
        val (s, pts, all) = AppState.io.async { Triple(scanStore.load(scanId), scanStore.loadPoints(scanId), scanStore.list()) }.await()
        if (s == null) {
            onBack()
            return@LaunchedEffect
        }
        val links = Align.link(all.associate { sc -> sc.id to sc.markers.associate { it.number to it.pose } }, scanId)
        linked = all.filter { it.id != scanId && it.id in links }.map { Linked(it, links.getValue(it.id)) }
        scan = s
        ownPoints = pts
    }

    // Build the plan and 3D data: this scan, plus linked scans moved into place when shown.
    LaunchedEffect(ownPoints, showLinked, linked) {
        val own = ownPoints ?: return@LaunchedEffect
        val others = if (showLinked) linked else emptyList()
        val p = withContext(Dispatchers.Default) {
            val parts = listOf(own) + others.map { l -> movedPoints(AppState.io.async { scanStore.loadPoints(l.scan.id) }.await(), l.t) }
            val all = FloatArray(parts.sumOf { it.size })
            var k = 0
            for (part in parts) { part.copyInto(all, k); k += part.size }
            prepare(all)
        }
        prep = p
        dist = p.radius * 2.5f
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

    fun update(s: Scan) {
        scan = s
        AppState.io.launch { scanStore.save(s) }
    }

    // Fit the plan to the screen once.
    LaunchedEffect(viewSize, prep, scan) {
        val p = prep ?: return@LaunchedEffect
        val s = scan ?: return@LaunchedEffect
        if (planScale != 0f || viewSize.width == 0) return@LaunchedEffect
        var x0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var z0 = Float.MAX_VALUE; var z1 = -Float.MAX_VALUE
        fun include(x: Float, z: Float) { x0 = min(x0, x); x1 = max(x1, x); z0 = min(z0, z); z1 = max(z1, z) }
        p.plan?.let { include(it.minX, it.minZ); include(it.minX + it.bmp.width * it.cell, it.minZ + it.bmp.height * it.cell) }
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

    BackHandler { if (selectedId != null) selectedId = null else onBack() }

    val s = scan
    val p = prep
    val selected = s?.pins?.firstOrNull { it.id == selectedId }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
            TextButton(onClick = { renaming = true }, modifier = Modifier.weight(1f)) {
                Text(s?.name ?: "", color = Color.White, maxLines = 1, style = MaterialTheme.typography.titleMedium)
            }
            if (linked.isNotEmpty()) {
                FilterChip(selected = showLinked, onClick = { showLinked = !showLinked }, label = { Text("Linked (${linked.size})") })
                Spacer(Modifier.width(6.dp))
            }
            FilterChip(selected = mode == ViewMode.PLAN, onClick = { mode = ViewMode.PLAN }, label = { Text("Plan") })
            Spacer(Modifier.width(6.dp))
            FilterChip(selected = mode == ViewMode.THREE_D, onClick = { mode = ViewMode.THREE_D }, label = { Text("3D") })
            Spacer(Modifier.width(4.dp))
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (s != null && p != null) {
                val tapR = with(density) { 24.dp.toPx() }
                Canvas(
                    Modifier
                        .fillMaxSize()
                        .onSizeChanged { viewSize = it }
                        .pointerInput(mode) {
                            detectTransformGestures { centroid, pan, zoom, _ ->
                                if (mode == ViewMode.PLAN) {
                                    val ns = (planScale * zoom).coerceIn(5f, 5000f)
                                    val z = ns / planScale
                                    planOffset = Offset(centroid.x - (centroid.x - planOffset.x) * z + pan.x, centroid.y - (centroid.y - planOffset.y) * z + pan.y)
                                    planScale = ns
                                } else {
                                    yaw += pan.x * 0.008f
                                    pitch = (pitch + pan.y * 0.008f).coerceIn(-1.5f, 1.5f)
                                    dist = (dist / zoom).coerceIn(0.3f, 500f)
                                }
                            }
                        }
                        .pointerInput(mode, addMode) {
                            detectTapGestures { tap ->
                                val cur = scan ?: return@detectTapGestures
                                val w = size.width.toFloat()
                                val h = size.height.toFloat()
                                val o = Orbit(yaw, pitch, dist, p.center, w, h)
                                val tmp = FloatArray(3)
                                fun screenOf(x: Float, y: Float, z: Float): Offset? =
                                    if (mode == ViewMode.PLAN) Offset(planOffset.x + x * planScale, planOffset.y + z * planScale)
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
                            val r = RectF(
                                planOffset.x + pl.minX * planScale, planOffset.y + pl.minZ * planScale,
                                planOffset.x + (pl.minX + pl.bmp.width * pl.cell) * planScale,
                                planOffset.y + (pl.minZ + pl.bmp.height * pl.cell) * planScale,
                            )
                            nc.drawBitmap(pl.bmp, null, r, null)
                        }
                        for (m in markerList) {
                            drawMarker(nc, planOffset.x + m.x * planScale, planOffset.y + m.z * planScale, m.number, dp)
                        }
                        for (ph in photoList) {
                            drawPhotoMarker(nc, planOffset.x + ph.x * planScale, planOffset.y + ph.z * planScale, ph.fx, ph.fz, dp)
                        }
                        for (pin in otherPins + s.pins) {
                            drawPin(nc, planOffset.x + pin.x * planScale, planOffset.y + pin.z * planScale, pin, pin.id == selectedId, dp)
                        }
                    } else {
                        val o = Orbit(yaw, pitch, dist, p.center, size.width, size.height)
                        val tmp = FloatArray(3)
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
                    Text("No points were recorded in this scan.", color = Color.Gray, modifier = Modifier.align(Alignment.Center))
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

/** A white dot for a photo, with a short line showing which way it faced (plan view). */
private fun drawPhotoMarker(nc: android.graphics.Canvas, x: Float, y: Float, fx: Float, fz: Float, dp: Float) {
    val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; strokeWidth = 2.5f * dp }
    if (fx != 0f || fz != 0f) nc.drawLine(x, y, x + fx * 18f * dp, y + fz * 18f * dp, p)
    nc.drawCircle(x, y, 6f * dp, p)
    p.color = android.graphics.Color.BLACK
    nc.drawCircle(x, y, 3f * dp, p)
}
