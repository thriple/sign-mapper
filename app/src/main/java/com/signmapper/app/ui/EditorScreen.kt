package com.signmapper.app.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Paint
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddAPhoto
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CropSquare
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.HorizontalRule
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.signmapper.app.AppState
import com.signmapper.app.data.Mark
import com.signmapper.app.data.PhotoDoc
import com.signmapper.app.data.PhotoStore
import com.signmapper.app.data.Shape
import com.signmapper.app.measure.Measure
import com.signmapper.app.export.PhotoHtml
import com.signmapper.app.render.MarkRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

private enum class Tool { MOVE, LINE, BOX, TEXT }

/** High-contrast presets for different lighting. */
internal val palette = listOf(
    0xFFFFFFFF, 0xFF000000, 0xFFFFEB3B, 0xFFFF9100, 0xFFF44336, 0xFFFF00FF, 0xFF00E5FF, 0xFF76FF03,
).map { it.toInt() }

private enum class SpeechTarget { VALUE, NOTE }

@Composable
fun EditorScreen(store: PhotoStore, photoId: String, onBack: () -> Unit, onNewPhoto: () -> Unit) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("editor", Context.MODE_PRIVATE) }

    var doc by remember { mutableStateOf<PhotoDoc?>(null) }
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var tool by remember { mutableStateOf(Tool.LINE) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var color by remember { mutableIntStateOf(prefs.getInt("color", palette[2])) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    var scale by remember { mutableFloatStateOf(0f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    // Zoomed in past the fit, labels and lines keep their size on screen (so crowded labels come apart).
    fun zoomK(): Float {
        val b = bitmap ?: return 1f
        if (scale == 0f || viewSize.width == 0 || viewSize.height == 0) return 1f
        val fit = min(viewSize.width.toFloat() / b.width, viewSize.height.toFloat() / b.height)
        return min(1f, fit / scale)
    }
    var speechTarget by remember { mutableStateOf<Pair<String, SpeechTarget>?>(null) }
    var voiceNonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(photoId) {
        val (d, b) = withContext(Dispatchers.IO) { store.load(photoId) to store.loadBitmap(photoId) }
        doc = d
        bitmap = b
        if (d == null || b == null) {
            Toast.makeText(context, "Couldn't open this photo", Toast.LENGTH_LONG).show()
            onBack()
        }
    }

    // Fit the photo to the screen once both sizes are known.
    LaunchedEffect(viewSize, bitmap) {
        val b = bitmap ?: return@LaunchedEffect
        if (scale == 0f && viewSize.width > 0 && viewSize.height > 0) {
            scale = min(viewSize.width.toFloat() / b.width, viewSize.height.toFloat() / b.height)
            offset = Offset((viewSize.width - b.width * scale) / 2, (viewSize.height - b.height * scale) / 2)
        }
    }

    // When the photo area changes size (the panel or keyboard opens), pan so the selected
    // mark and its label are on screen.
    LaunchedEffect(viewSize) {
        val d = doc ?: return@LaunchedEffect
        val m = d.marks.firstOrNull { it.id == selectedId } ?: return@LaunchedEffect
        if (scale == 0f || viewSize.width == 0 || viewSize.height == 0) return@LaunchedEffect
        var l = min(m.x1, m.x2)
        var t = min(m.y1, m.y2)
        var r = max(m.x1, m.x2)
        var b = max(m.y1, m.y2)
        MarkRenderer.labelBounds(d, m, selectedId, zoomK())?.let { lb ->
            l = min(l, lb.left); t = min(t, lb.top); r = max(r, lb.right); b = max(b, lb.bottom)
        }
        val margin = with(density) { 16.dp.toPx() }
        // Screen position of an image span [lo, hi] along one axis; returns how far to move it.
        fun shift(lo: Float, hi: Float, origin: Float, size: Float): Float {
            val a = lo * scale + origin
            val z = hi * scale + origin
            return when {
                z - a > size - 2 * margin -> size / 2 - (a + z) / 2 // too big: centre it
                a < margin -> margin - a
                z > size - margin -> size - margin - z
                else -> 0f
            }
        }
        offset = Offset(
            offset.x + shift(l, r, offset.x, viewSize.width.toFloat()),
            offset.y + shift(t, b, offset.y, viewSize.height.toFloat()),
        )
    }

    // Refresh the list thumbnail when leaving this photo.
    DisposableEffect(photoId) {
        onDispose {
            val d = doc
            val b = bitmap
            if (d != null && b != null) AppState.io.launch {
                store.writeThumb(d, b)
                withContext(Dispatchers.Main) { AppState.thumbsVersion++ }
            }
        }
    }

    fun persist(d: PhotoDoc) {
        AppState.io.launch { store.save(d) }
    }

    fun update(d: PhotoDoc, save: Boolean = true) {
        doc = d
        if (save) persist(d)
    }

    fun updateMark(m: Mark, save: Boolean = true) {
        val d = doc ?: return
        update(d.copy(marks = d.marks.map { if (it.id == m.id) m else it }), save)
    }

    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val target = speechTarget
        speechTarget = null
        val heard = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        if (r.resultCode != Activity.RESULT_OK || heard.isNullOrEmpty() || target == null) return@rememberLauncherForActivityResult
        val m = doc?.marks?.firstOrNull { it.id == target.first } ?: return@rememberLauncherForActivityResult
        when (target.second) {
            SpeechTarget.VALUE -> {
                val hit = if (m.shape == Shape.BOX) Measure.parseDims(heard)
                else Measure.parseInches(heard)?.let { (said, v) -> said to (v to null) }
                if (hit == null) {
                    Toast.makeText(context, "No number in “${heard[0]}”", Toast.LENGTH_LONG).show()
                } else {
                    val (said, dims) = hit
                    val nm = m.copy(inches = dims.first, inches2 = dims.second)
                    updateMark(nm)
                    voiceNonce++
                    Toast.makeText(context, "“$said” → ${valueText(nm)}", Toast.LENGTH_SHORT).show()
                }
            }
            SpeechTarget.NOTE -> {
                val text = Measure.convertNote(heard[0])
                updateMark(m.copy(note = if (m.note.isBlank()) text else m.note.trimEnd() + " " + text))
            }
        }
    }

    fun listen(markId: String, target: SpeechTarget) {
        speechTarget = markId to target
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_PROMPT, if (target == SpeechTarget.VALUE) "Say the measurement" else "Say the note")
        }
        try {
            speech.launch(intent)
        } catch (e: ActivityNotFoundException) {
            speechTarget = null
            Toast.makeText(context, "Voice typing isn't available on this phone", Toast.LENGTH_LONG).show()
        }
    }

    fun export(share: Boolean) {
        val d = doc ?: return
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bmp = store.renderMarked(d)
                    try {
                        if (share) {
                            val dir = File(context.cacheDir, "shared").apply { mkdirs() }
                            dir.listFiles()?.forEach { it.delete() }
                            val f = File(dir, "Memap_${System.currentTimeMillis()}.jpg")
                            f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                            FileProvider.getUriForFile(context, "${context.packageName}.files", f)
                        } else {
                            store.saveToGallery(bmp, "Memap", "Memap_") ?: error("gallery refused the file")
                        }
                    } finally {
                        bmp.recycle()
                    }
                }
            }
            result.onSuccess { uri ->
                if (share) {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "image/jpeg"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(send, "Share marked photo"))
                } else {
                    Toast.makeText(context, "Saved to Pictures/Memap", Toast.LENGTH_SHORT).show()
                }
            }.onFailure {
                Toast.makeText(context, "Export failed: ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // A web page of the photo and its marks: whoever opens it can zoom in and the labels stay apart.
    fun shareWebPage() {
        val d = doc ?: return
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val template = context.assets.open("photo/photo.html").bufferedReader().use { it.readText() }
                    val marks = d.marks.map { m ->
                        PhotoHtml.Mark(m.shape.name, m.x1, m.y1, m.x2, m.y2, m.color, MarkRenderer.haloColor(m.color), MarkRenderer.labelLines(m))
                    }
                    val date = java.text.SimpleDateFormat("MMM d, yyyy h:mm a", java.util.Locale.US).format(java.util.Date(d.created))
                    val title = d.name.trim().ifEmpty { "Memap photo $date" }
                    val html = PhotoHtml.build(template, title, store.photoFile(d.id).readBytes(), d.width, d.height, marks)
                    val dir = File(context.cacheDir, "shared").apply { mkdirs() }
                    dir.listFiles()?.forEach { it.delete() }
                    // Named after the photo, for sorting the files out later.
                    val safe = d.name.trim().replace(Regex("[^\\p{L}\\p{N} ._-]+"), "_").take(80).trim()
                    val f = File(dir, if (safe.isEmpty()) "Memap_${System.currentTimeMillis()}.html" else "$safe.html")
                    f.writeText(html)
                    FileProvider.getUriForFile(context, "${context.packageName}.files", f)
                }
            }
            result.onSuccess { uri ->
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/html"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(send, "Share zoomable web page"))
            }.onFailure {
                Toast.makeText(context, "Export failed: ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }
    var shareMenu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<String?>(null) }

    renaming?.let { text ->
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Name this photo") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { renaming = it },
                    singleLine = true,
                    placeholder = { Text("e.g. Truck, driver side") },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    doc?.let {
                        val d = it.copy(name = text.trim())
                        update(d, save = false)
                        // Saved, then the home list reloads with the new name.
                        AppState.io.launch { store.save(d); withContext(Dispatchers.Main) { AppState.thumbsVersion++ } }
                    }
                    renaming = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } },
        )
    }

    BackHandler {
        if (selectedId != null) selectedId = null else onBack()
    }

    val selected = doc?.marks?.firstOrNull { it.id == selectedId }

    Column(Modifier.fillMaxSize()) {
        // Top bar
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
            // The photo's name: tap to rename.
            val name = doc?.name.orEmpty()
            Text(
                name.ifBlank { "Tap to name" },
                color = if (name.isBlank()) Color.White.copy(alpha = 0.5f) else Color.White,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).clickable { renaming = name }.padding(vertical = 12.dp, horizontal = 4.dp),
            )
            IconButton(onClick = onNewPhoto) { Icon(Icons.Filled.AddAPhoto, "Next photo", tint = Color.White) }
            Box {
                IconButton(onClick = { shareMenu = true }) { Icon(Icons.Filled.Share, "Share", tint = Color.White) }
                DropdownMenu(expanded = shareMenu, onDismissRequest = { shareMenu = false }) {
                    DropdownMenuItem(text = { Text("Picture (JPEG)") }, onClick = { shareMenu = false; export(share = true) })
                    DropdownMenuItem(text = { Text("Web page (zoomable)") }, onClick = { shareMenu = false; shareWebPage() })
                }
            }
            IconButton(onClick = { export(share = false) }) { Icon(Icons.Filled.Download, "Save to gallery", tint = Color.White) }
        }

        // Photo + marks
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            Canvas(
                Modifier
                    .fillMaxSize()
                    .onSizeChanged { viewSize = it }
                    .pointerInput(Unit) {
                        val slop = viewConfiguration.touchSlop
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            val d0 = doc ?: return@awaitEachGesture
                            if (scale == 0f) return@awaitEachGesture
                            fun toImage(p: Offset) = Offset((p.x - offset.x) / scale, (p.y - offset.y) / scale)
                            fun clamp(p: Offset) = Offset(p.x.coerceIn(0f, d0.width.toFloat()), p.y.coerceIn(0f, d0.height.toFloat()))
                            val start = toImage(down.position)
                            val tol = 28.dp.toPx() / scale

                            val sel = d0.marks.firstOrNull { it.id == selectedId }
                            val handle = sel?.let { m ->
                                MarkRenderer.handlePoints(m).indexOfFirst { (x, y) -> hypot(x - start.x, y - start.y) < tol * 1.3f }
                                    .takeIf { it >= 0 }
                            }
                            val hit = hitMark(d0, start, tol, selectedId, zoomK())
                            val grabbed: Mark? = when {
                                handle != null -> sel
                                tool == Tool.MOVE || tool == Tool.TEXT -> hit
                                hit != null && hit.id == selectedId -> hit // drag the selected mark in any tool
                                else -> null
                            }
                            var drawnId: String? = null
                            var moved = false
                            var multi = false

                            while (true) {
                                val ev = awaitPointerEvent()
                                val pressed = ev.changes.filter { it.pressed }
                                if (pressed.isEmpty()) break
                                if (pressed.size >= 2 || multi) {
                                    if (!multi) {
                                        multi = true
                                        // A second finger means zoom, not drawing.
                                        drawnId?.let { id -> doc?.let { d -> update(d.copy(marks = d.marks.filter { it.id != id }), save = false) } }
                                        if (drawnId != null) selectedId = null
                                        drawnId = null
                                    }
                                    if (pressed.size >= 2) {
                                        val zoom = ev.calculateZoom()
                                        val pan = ev.calculatePan()
                                        val c = ev.calculateCentroid()
                                        if (c != Offset.Unspecified) {
                                            val fit = min(viewSize.width.toFloat() / d0.width, viewSize.height.toFloat() / d0.height)
                                            val newScale = (scale * zoom).coerceIn(fit * 0.5f, fit * 25f)
                                            val z = newScale / scale
                                            offset = Offset(c.x - (c.x - offset.x) * z + pan.x, c.y - (c.y - offset.y) * z + pan.y)
                                            scale = newScale
                                        }
                                    }
                                } else {
                                    val ch = pressed[0]
                                    if (!moved && (ch.position - down.position).getDistance() > slop) moved = true
                                    if (moved) {
                                        val p = toImage(ch.position)
                                        val d = doc ?: break
                                        when {
                                            grabbed != null && handle != null -> {
                                                val q = clamp(p)
                                                val m = grabbed
                                                val nm = when (m.shape) {
                                                    Shape.LINE -> if (handle == 0) m.copy(x1 = q.x, y1 = q.y) else m.copy(x2 = q.x, y2 = q.y)
                                                    Shape.BOX -> when (handle) {
                                                        0 -> m.copy(x1 = q.x, y1 = q.y)
                                                        1 -> m.copy(x2 = q.x, y1 = q.y)
                                                        2 -> m.copy(x2 = q.x, y2 = q.y)
                                                        else -> m.copy(x1 = q.x, y2 = q.y)
                                                    }
                                                    Shape.TEXT -> m
                                                }
                                                updateMark(nm, save = false)
                                            }
                                            grabbed != null -> {
                                                val dx = p.x - start.x
                                                val dy = p.y - start.y
                                                selectedId = grabbed.id
                                                updateMark(grabbed.copy(x1 = grabbed.x1 + dx, y1 = grabbed.y1 + dy, x2 = grabbed.x2 + dx, y2 = grabbed.y2 + dy), save = false)
                                            }
                                            tool == Tool.LINE || tool == Tool.BOX -> {
                                                val q = clamp(p)
                                                val s = clamp(start)
                                                val id = drawnId
                                                if (id == null) {
                                                    val m = Mark(
                                                        shape = if (tool == Tool.LINE) Shape.LINE else Shape.BOX,
                                                        x1 = s.x, y1 = s.y, x2 = q.x, y2 = q.y, color = color,
                                                    )
                                                    drawnId = m.id
                                                    selectedId = m.id
                                                    update(d.copy(marks = d.marks + m), save = false)
                                                } else {
                                                    d.marks.firstOrNull { it.id == id }?.let { updateMark(it.copy(x2 = q.x, y2 = q.y), save = false) }
                                                }
                                            }
                                            else -> {
                                                // Move tool on empty space (or text tool drag): pan.
                                                offset += ch.position - ch.previousPosition
                                            }
                                        }
                                    }
                                }
                                ev.changes.forEach { it.consume() }
                            }

                            val d = doc ?: return@awaitEachGesture
                            if (!multi && !moved) {
                                // A tap: select what was hit, or place text.
                                when {
                                    hit != null -> selectedId = hit.id
                                    tool == Tool.TEXT -> {
                                        val q = clamp(start)
                                        val m = Mark(shape = Shape.TEXT, x1 = q.x, y1 = q.y, color = color)
                                        selectedId = m.id
                                        update(d.copy(marks = d.marks + m))
                                    }
                                    else -> selectedId = null
                                }
                            } else if (!multi) {
                                // Drop lines and boxes too small to be on purpose.
                                val id = drawnId
                                val m = d.marks.firstOrNull { it.id == id }
                                if (m != null && hypot(m.x2 - m.x1, m.y2 - m.y1) < tol) {
                                    selectedId = null
                                    update(d.copy(marks = d.marks.filter { it.id != id }))
                                } else {
                                    persist(d)
                                }
                            }
                        }
                    }
            ) {
                val b = bitmap ?: return@Canvas
                val d = doc ?: return@Canvas
                if (scale == 0f) return@Canvas
                val handleR = with(density) { 10.dp.toPx() } / scale
                drawIntoCanvas { c ->
                    val nc = c.nativeCanvas
                    nc.save()
                    nc.translate(offset.x, offset.y)
                    nc.scale(scale, scale)
                    nc.drawBitmap(b, 0f, 0f, bitmapPaint)
                    MarkRenderer.draw(nc, d, selectedId, handleR, zoomK())
                    nc.restore()
                }
            }
        }

        // Selected mark: value, note, delete
        if (selected != null) {
            MarkPanel(
                mark = selected,
                voiceNonce = voiceNonce,
                onChange = { updateMark(it) },
                onSpeakValue = { listen(selected.id, SpeechTarget.VALUE) },
                onSpeakNote = { listen(selected.id, SpeechTarget.NOTE) },
                onDelete = {
                    val d = doc
                    if (d != null) update(d.copy(marks = d.marks.filter { it.id != selected.id }))
                    selectedId = null
                },
                onDone = { selectedId = null },
            )
        }

        // Tools and colours
        Surface(color = Ui.Panel) {
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    ToolButton(Icons.Filled.PanTool, "Move", tool == Tool.MOVE) { tool = Tool.MOVE }
                    ToolButton(Icons.Filled.HorizontalRule, "Line", tool == Tool.LINE) { tool = Tool.LINE }
                    ToolButton(Icons.Filled.CropSquare, "Box", tool == Tool.BOX) { tool = Tool.BOX }
                    ToolButton(Icons.Filled.TextFields, "Text", tool == Tool.TEXT) { tool = Tool.TEXT }
                }
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    val current = selected?.color ?: color
                    palette.forEach { c ->
                        Box(
                            Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(Color(c))
                                .border(if (c == current) 3.dp else 1.dp, if (c == current) Color.White else Ui.Muted, CircleShape)
                                .clickable {
                                    color = c
                                    prefs.edit().putInt("color", c).apply()
                                    selected?.let { updateMark(it.copy(color = c)) }
                                }
                        )
                    }
                }
            }
        }
    }
}

private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

/** 42.375" for a line, 24" x 12" for a box with two values, a dash when empty. */
private fun valueText(m: Mark): String {
    val w = m.inches ?: return "—"
    val h = m.inches2
    return if (h != null) Measure.formatDims(w, h) else Measure.formatInches(w)
}

private fun feetText(m: Mark): String? {
    val w = m.inches ?: return null
    val h = m.inches2
    return if (h != null) Measure.formatDimsFeet(w, h) else Measure.formatFeetInches(w)
}

private fun distToSegment(px: Float, py: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
    val dx = x2 - x1
    val dy = y2 - y1
    val len2 = dx * dx + dy * dy
    val t = if (len2 == 0f) 0f else (((px - x1) * dx + (py - y1) * dy) / len2).coerceIn(0f, 1f)
    return hypot(px - (x1 + t * dx), py - (y1 + t * dy))
}

/** The top-most mark under [p]: lines, box edges and labels first, then box insides. */
private fun hitMark(d: PhotoDoc, p: Offset, tol: Float, selectedId: String?, k: Float): Mark? {
    val top = d.marks.reversed()
    top.firstOrNull { m ->
        val label = MarkRenderer.labelBounds(d, m, selectedId, k)
        if (label != null && label.left - tol / 2 <= p.x && p.x <= label.right + tol / 2 &&
            label.top - tol / 2 <= p.y && p.y <= label.bottom + tol / 2
        ) return@firstOrNull true
        when (m.shape) {
            Shape.LINE -> distToSegment(p.x, p.y, m.x1, m.y1, m.x2, m.y2) < tol
            Shape.BOX -> listOf(
                floatArrayOf(m.x1, m.y1, m.x2, m.y1), floatArrayOf(m.x2, m.y1, m.x2, m.y2),
                floatArrayOf(m.x2, m.y2, m.x1, m.y2), floatArrayOf(m.x1, m.y2, m.x1, m.y1),
            ).any { s -> distToSegment(p.x, p.y, s[0], s[1], s[2], s[3]) < tol }
            Shape.TEXT -> false
        }
    }?.let { return it }
    return top.firstOrNull { m ->
        m.shape == Shape.BOX && p.x in min(m.x1, m.x2)..max(m.x1, m.x2) && p.y in min(m.y1, m.y2)..max(m.y1, m.y2)
    }
}

@Composable
private fun ToolButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, active: Boolean, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(
            onClick = onClick,
            colors = IconButtonDefaults.iconButtonColors(
                containerColor = if (active) MaterialTheme.colorScheme.primary else Color.Transparent,
                contentColor = if (active) MaterialTheme.colorScheme.onPrimary else Color.White,
            ),
        ) { Icon(icon, label) }
        Text(label, style = MaterialTheme.typography.labelSmall, color = Ui.Soft)
    }
}

@Composable
private fun MarkPanel(
    mark: Mark,
    voiceNonce: Int,
    onChange: (Mark) -> Unit,
    onSpeakValue: () -> Unit,
    onSpeakNote: () -> Unit,
    onDelete: () -> Unit,
    onDone: () -> Unit,
) {
    val focus = LocalFocusManager.current
    Surface(color = Ui.Raised) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            if (mark.shape != Shape.TEXT) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = onSpeakValue, modifier = Modifier.height(56.dp)) {
                        Icon(Icons.Filled.Mic, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Speak")
                    }
                    Spacer(Modifier.width(10.dp))
                    // Typed values go through the same parser: "42 3/8", "6' 4.5", "5 16ths".
                    val isBox = mark.shape == Shape.BOX
                    var typed by remember(mark.id, voiceNonce) {
                        val w = mark.inches
                        val h = mark.inches2
                        mutableStateOf(
                            when {
                                w != null && h != null -> Measure.formatNumber(w) + " x " + Measure.formatNumber(h)
                                w != null -> Measure.formatNumber(w)
                                else -> ""
                            }
                        )
                    }
                    OutlinedTextField(
                        value = typed,
                        onValueChange = { t ->
                            typed = t
                            if (t.isBlank()) {
                                onChange(mark.copy(inches = null, inches2 = null))
                            } else if (isBox) {
                                Measure.parseDims(t)?.let { onChange(mark.copy(inches = it.first, inches2 = it.second)) }
                            } else {
                                Measure.parseInches(t)?.let { onChange(mark.copy(inches = it)) }
                            }
                        },
                        label = { Text(if (isBox) "Inches (24 x 12)" else "Inches") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(horizontalAlignment = Alignment.End) {
                        Text(valueText(mark), color = Color.White, style = MaterialTheme.typography.titleLarge)
                        feetText(mark)?.let { Text("($it)", color = Ui.Soft, style = MaterialTheme.typography.bodySmall) }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = mark.note,
                    onValueChange = { onChange(mark.copy(note = it)) },
                    label = { Text(if (mark.shape == Shape.TEXT) "Text" else "Note (optional)") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onSpeakNote) { Icon(Icons.Filled.Mic, "Speak note", tint = Color.White) }
                IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, "Delete", tint = Ui.Bad) }
                IconButton(onClick = { focus.clearFocus(); onDone() }) { Icon(Icons.Filled.Check, "Done", tint = Color.White) }
            }
        }
    }
}
