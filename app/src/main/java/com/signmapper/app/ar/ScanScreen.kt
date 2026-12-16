package com.signmapper.app.ar

import com.signmapper.app.ui.Ui
import androidx.compose.runtime.LaunchedEffect
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.opengl.GLSurfaceView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddLocationAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.signmapper.app.data.PhotoPin
import com.signmapper.app.data.PhotoStore
import com.signmapper.app.ui.PinPanel
import com.signmapper.app.ui.palette
import com.signmapper.app.ui.pinLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

/**
 * The live AR scan: camera view with the collected points and pins, a crosshair,
 * a Pin button (drops a pin where the crosshair points) and a shutter (grabs the frame,
 * pins it where it was taken, and opens it in the photo editor).
 */
@Composable
fun ScanScreen(live: LiveScan, photoStore: PhotoStore, onPhotoTaken: (String) -> Unit, onFinish: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("editor", Context.MODE_PRIVATE) }
    val photoTaken by rememberUpdatedState(onPhotoTaken)
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    val glView = remember {
        GLSurfaceView(context).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            setRenderer(
                ArRenderer(
                    context = context,
                    live = live,
                    onPinPlaced = { x, y, z -> live.addPin(x, y, z, prefs.getInt("pinColor", palette[2])) },
                    onCaptured = { shot ->
                        saving = true
                        scope.launch {
                            val doc = withContext(Dispatchers.IO) {
                                runCatching {
                                    val bmp = ArRenderer.toBitmap(shot)
                                    photoStore.importBitmap(bmp).also { bmp.recycle() }
                                }
                            }
                            saving = false
                            doc.onSuccess {
                                live.addPhoto(PhotoPin(it.id, shot.pose, shot.intrinsics, shot.rotation))
                                photoTaken(it.id)
                            }.onFailure {
                                Toast.makeText(context, "Couldn't save the photo: ${it.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onMessage = { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() },
                    onMarker = { n, pose, scale ->
                        live.markerSeen(n, pose, scale)?.let {
                            Toast.makeText(context, it, if (it.endsWith("found")) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
                        }
                    },
                )
            )
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            // Long stretches without touching the screen are normal while scanning.
            keepScreenOn = true
        }
    }

    // Start and stop the camera with the screen and the app.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, live) {
        val activity = context.findActivity()
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    error = if (activity == null) "No activity" else live.resume(activity)
                    glView.onResume()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    glView.onPause()
                    live.pause()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            glView.onPause() // waits for the render thread to stop
            live.pause()
            if (live.finished) live.close()
        }
    }

    BackHandler {
        if (live.selectedPinId != null) live.selectedPinId = null else onFinish()
    }

    val scan = live.scan
    val selected = scan.pins.firstOrNull { it.id == live.selectedPinId }

    Box(Modifier.fillMaxSize()) {
        AndroidView(factory = { glView }, modifier = Modifier.fillMaxSize())

        // Pin labels; tap one to edit it.
        scan.pins.forEach { p ->
            val pos: Offset = live.pinScreen[p.id] ?: return@forEach
            Text(
                pinLabel(p).ifEmpty { "Pin" },
                color = Color.White,
                fontSize = 14.sp,
                modifier = Modifier
                    .offset { IntOffset(pos.x.toInt() + 24, pos.y.toInt() - 20) }
                    .background(Color(0xAA000000), RoundedCornerShape(4.dp))
                    .clickable { live.selectedPinId = p.id }
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            )
        }

        // Photos taken in this scan: a camera badge; tap to open the photo.
        scan.photos.forEach { ph ->
            val pos: Offset = live.pinScreen["photo:${ph.photoId}"] ?: return@forEach
            Box(
                Modifier
                    .offset { IntOffset(pos.x.toInt() - 18.dp.roundToPx(), pos.y.toInt() - 18.dp.roundToPx()) }
                    .size(36.dp)
                    .background(Color.White, RoundedCornerShape(8.dp))
                    .clickable { photoTaken(ph.photoId) },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.PhotoCamera, "Open photo", tint = Color.Black, modifier = Modifier.size(22.dp)) }
        }

        // Spots where the depth stays unsure (ConfidenceGrid): hollow white triangles, point up.
        // Aim at them from closer or another angle until they clear.
        if (live.warnScreen.isNotEmpty() || live.clearedScreen.isNotEmpty()) {
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                val r = 14.dp.toPx()
                // Just cleared: a green outline that grows and fades (about 0.6 s).
                for ((p, f) in live.clearedScreen) {
                    val rr = r * (1f + 0.6f * f)
                    val path = androidx.compose.ui.graphics.Path().apply {
                        moveTo(p.x, p.y - rr); lineTo(p.x + rr * 0.87f, p.y + rr * 0.5f); lineTo(p.x - rr * 0.87f, p.y + rr * 0.5f); close()
                    }
                    drawPath(path, Color(0xFF4CE07A).copy(alpha = 1f - f), style = Stroke(2.5.dp.toPx()))
                }
                for (p in live.warnScreen) {
                    val path = androidx.compose.ui.graphics.Path().apply {
                        moveTo(p.x, p.y - r); lineTo(p.x + r * 0.87f, p.y + r * 0.5f); lineTo(p.x - r * 0.87f, p.y + r * 0.5f); close()
                    }
                    drawPath(path, Color.Black.copy(alpha = 0.5f), style = Stroke(4.5.dp.toPx()))
                    drawPath(path, Color.White, style = Stroke(2.dp.toPx()))
                }
            }
        }

        // Printed markers seen in this scan.
        scan.markers.forEach { m ->
            val pos: Offset = live.pinScreen["marker:${m.number}"] ?: return@forEach
            val readNow = System.currentTimeMillis() - (live.markerReadAt[m.number] ?: 0L) < 1500
            Text(
                if (readNow) "Marker ${m.number} ✓" else "Marker ${m.number}",
                color = Color.Black,
                fontSize = 14.sp,
                modifier = Modifier
                    .offset { IntOffset(pos.x.toInt() + 24, pos.y.toInt() - 20) }
                    .background(Color(ArRenderer.MARKER_COLOR), RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            )
        }

        // Crosshair: pins go where it points.
        if (live.started) Canvas(Modifier.align(Alignment.Center).size(44.dp)) {
            val c = Offset(size.width / 2, size.height / 2)
            val col = if (live.tracking) Color.White else Ui.Muted
            drawCircle(Color.Black.copy(alpha = 0.5f), radius = 15.dp.toPx(), center = c, style = Stroke(4.dp.toPx()))
            drawCircle(col, radius = 15.dp.toPx(), center = c, style = Stroke(2.dp.toPx()))
            drawCircle(col, radius = 2.dp.toPx(), center = c)
        }

        // Top: close, name, status
        var details by remember { mutableStateOf(false) }
        // Battery temperature, in °C; needs no permission. Checked every 5 s.
        var tempC by remember { mutableStateOf<Float?>(null) }
        LaunchedEffect(Unit) {
            while (true) {
                val t = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                tempC = t?.takeIf { it != Int.MIN_VALUE }?.let { it / 10f }
                delay(5000)
            }
        }
        Row(
            Modifier.fillMaxWidth().background(Color(0x88000000)).padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onFinish) { Icon(Icons.Filled.Close, "Finish scan", tint = Color.White) }
            // A dot for tracking and the frame count; tap for the other counts.
            Column(Modifier.weight(1f).clickable { details = !details }) {
                Text(scan.name, color = Color.White, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).background(if (live.tracking) Ui.Good else Ui.Warn, CircleShape))
                    Text(
                        when {
                            !live.tracking -> "  ${live.status}"
                            !live.started -> "  Ready: nothing is recorded until Start"
                            else -> "  ${live.keyframeCount} frames"
                        },
                        color = if (live.tracking) Color.White else Ui.Warn,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (details) {
                    Text(
                        "${live.status} · ${live.pointCount} pts · ${scan.pins.size} pins · ${scan.photos.size} photos" +
                            if (scan.markers.isEmpty()) "" else " · markers ${scan.markers.map { it.number }.sorted().joinToString(",")}",
                        color = Ui.Soft,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            tempC?.let {
                Text(
                    "%.0f°C".format(it),
                    Modifier.padding(horizontal = 8.dp),
                    color = if (it >= 40f) Ui.Warn else Ui.Soft,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }

        // Keyframes need sharp frames; quick turns smear them, leaving gaps in the splats.
        if (live.turnSlower) {
            Text(
                "Turn slower",
                Modifier.align(Alignment.TopCenter).padding(top = 72.dp)
                    .background(Color(0xCC000000), RoundedCornerShape(8.dp)).padding(horizontal = 14.dp, vertical = 6.dp),
                color = Ui.Warn,
                style = MaterialTheme.typography.titleMedium,
            )
        }

        // Bottom: pin editor, or the main buttons
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
            if (selected != null) {
                PinPanel(
                    pin = selected,
                    onChange = {
                        live.updatePin(it)
                        prefs.edit().putInt("pinColor", it.color).apply()
                    },
                    onDelete = { live.deletePin(selected.id) },
                    onDone = { live.selectedPinId = null },
                )
            } else {
                Row(
                    Modifier.fillMaxWidth().background(Color(0x88000000)).padding(vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(onClick = { live.wantPin = true }, enabled = live.tracking && live.started, modifier = Modifier.height(56.dp)) {
                        Icon(Icons.Filled.AddLocationAlt, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Pin")
                    }
                    FilledIconButton(
                        onClick = { live.wantPhoto = true },
                        enabled = live.tracking && live.started && !saving,
                        modifier = Modifier.size(72.dp),
                        shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color.White, contentColor = Color.Black),
                    ) { Icon(Icons.Filled.PhotoCamera, "Take photo", modifier = Modifier.size(32.dp)) }
                    OutlinedButton(onClick = onFinish, modifier = Modifier.height(56.dp)) { Text("Done") }
                }
            }
        }

        if (saving) CircularProgressIndicator(Modifier.align(Alignment.Center))

        // ARCore takes a few seconds to start the camera and find its feet: a spinner with what it's
        // waiting for, until tracking starts the first time.
        var started by remember { mutableStateOf(false) }
        LaunchedEffect(live.tracking) { if (live.tracking) started = true }
        if (!started && error == null && !saving) {
            Column(
                Modifier.align(Alignment.Center).background(Color(0xCC000000), RoundedCornerShape(12.dp)).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator(Modifier.size(36.dp))
                Spacer(Modifier.height(12.dp))
                Text(live.status, color = Color.White, style = MaterialTheme.typography.bodyMedium)
            }
        }

        // Recording waits for Start, so opening the camera early records nothing.
        if (started && !live.started && error == null) {
            Button(
                onClick = { live.start() },
                modifier = Modifier.align(Alignment.Center).size(width = 200.dp, height = 88.dp),
                shape = RoundedCornerShape(44.dp),
            ) { Text("Start", style = MaterialTheme.typography.headlineMedium) }
        }

        error?.let { msg ->
            Column(
                Modifier.align(Alignment.Center).background(Color(0xDD000000), RoundedCornerShape(8.dp)).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(msg, color = Color.White)
                Spacer(Modifier.height(12.dp))
                Button(onClick = onFinish) { Text("Close") }
            }
        }
    }
}
