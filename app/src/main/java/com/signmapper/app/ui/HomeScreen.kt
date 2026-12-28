package com.signmapper.app.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AssistChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import com.signmapper.app.data.ScanGroup
import java.util.UUID
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextAlign
import com.signmapper.app.AppState
import com.signmapper.app.data.PhotoDoc
import com.signmapper.app.data.PhotoStore
import com.signmapper.app.data.Scan
import com.signmapper.app.data.ScanStore
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.Tab
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.TabRow
import androidx.compose.material3.Switch
import androidx.compose.runtime.mutableIntStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import com.signmapper.app.splat.MakeSplatsDialog
import com.signmapper.app.splat.SplatJobs
import com.signmapper.app.splat.splatListLabel

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    store: PhotoStore,
    scanStore: ScanStore,
    onOpen: (String) -> Unit,
    onTakePhoto: () -> Unit,
    onPickPhoto: () -> Unit,
    onNewScan: (outdoor: Boolean, flat: Boolean, stills: Boolean, closeUp: Boolean) -> Unit,
    onEndoscope: () -> Unit,
    onOpenScan: (String) -> Unit,
    tab: Int,
    onTab: (Int) -> Unit,
) {
    var docs by remember { mutableStateOf<List<PhotoDoc>>(emptyList()) }
    var reload by remember { mutableStateOf(0) }
    var confirmDelete by remember { mutableStateOf<PhotoDoc?>(null) }

    LaunchedEffect(AppState.thumbsVersion, reload) {
        docs = withContext(Dispatchers.IO) { store.list() }
    }
    // Older photos' thumbnails, redrawn with the current label layout (once).
    LaunchedEffect(Unit) {
        if (withContext(Dispatchers.IO) { runCatching { store.refreshThumbs() }.getOrDefault(false) }) AppState.thumbsVersion++
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        // App name with the build number (the GitHub build that made this APK), to tell installs apart.
        val context = LocalContext.current
        val build = remember {
            runCatching { context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode }.getOrNull()
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Text("Memap", style = MaterialTheme.typography.headlineMedium, color = Color.White)
            if (build != null) {
                Spacer(Modifier.width(8.dp))
                Text("build $build", style = MaterialTheme.typography.bodyMedium, color = Ui.Muted, modifier = Modifier.padding(bottom = 4.dp))
            }
        }
        Spacer(Modifier.height(8.dp))
        TabRow(selectedTabIndex = tab, containerColor = Color.Transparent) {
            Tab(selected = tab == 0, onClick = { onTab(0) }, text = { Text("Photos") })
            Tab(selected = tab == 1, onClick = { onTab(1) }, text = { Text("Scans") })
        }
        Spacer(Modifier.height(16.dp))
        if (tab == 1) {
            ScansTab(scanStore, onNewScan, onEndoscope, onOpenScan)
            return@Column
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onTakePhoto, modifier = Modifier.weight(1f).height(64.dp)) {
                Icon(Icons.Filled.PhotoCamera, null)
                Spacer(Modifier.width(8.dp))
                Text("Take photo")
            }
            OutlinedButton(onClick = onPickPhoto, modifier = Modifier.weight(1f).height(64.dp)) {
                Icon(Icons.Filled.PhotoLibrary, null)
                Spacer(Modifier.width(8.dp))
                Text("From gallery")
            }
        }
        Spacer(Modifier.height(16.dp))
        if (docs.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No photos yet", color = Ui.Muted)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(150.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(docs, key = { it.id }) { doc ->
                    Column(
                        Modifier.combinedClickable(
                            onClick = { onOpen(doc.id) },
                            onLongClick = { confirmDelete = doc },
                        )
                    ) {
                        Thumb(store, doc)
                        if (doc.name.isNotBlank()) {
                            Text(
                                doc.name,
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color.White,
                                maxLines = 2,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        Text(
                            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(doc.created)) +
                                "  ·  ${doc.marks.size} marks",
                            style = MaterialTheme.typography.bodySmall,
                            color = Ui.Soft,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
        }
    }

    confirmDelete?.let { doc ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete this photo?") },
            text = { Text("Its marks are deleted too. Copies already saved to the gallery stay.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    AppState.io.launch {
                        store.delete(doc.id)
                        withContext(Dispatchers.Main) { reload++ }
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

/** Colour codes offered for scan groups. */
private val groupColors = listOf(
    0xFFF44336, 0xFFFF9800, 0xFFFFEB3B, 0xFF4CAF50, 0xFF00BCD4, 0xFF2196F3, 0xFF9C27B0, 0xFFE91E63,
).map { it.toInt() }

/** What the group dialog is doing: grouping the selected scans, or editing an existing group. */
private sealed class GroupEdit {
    object NewFromSelection : GroupEdit()
    class Existing(val group: ScanGroup) : GroupEdit()
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun ScansTab(scanStore: ScanStore, onNewScan: (outdoor: Boolean, flat: Boolean, stills: Boolean, closeUp: Boolean) -> Unit, onEndoscope: () -> Unit, onOpenScan: (String) -> Unit) {
    var scans by remember { mutableStateOf<List<Scan>>(emptyList()) }
    var groups by remember { mutableStateOf<List<ScanGroup>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmDelete by remember { mutableStateOf(false) }
    var makeSplats by remember { mutableStateOf(false) }
    val appContext = LocalContext.current.applicationContext
    var editing by remember { mutableStateOf<GroupEdit?>(null) }
    LaunchedEffect(reload) {
        val (s, g) = withContext(Dispatchers.IO) { scanStore.list() to scanStore.groups() }
        scans = s
        groups = g
        selected = selected.filter { id -> s.any { it.id == id } }.toSet()
    }
    fun change(work: () -> Unit) {
        AppState.io.launch {
            work()
            withContext(Dispatchers.Main) { reload++ }
        }
    }

    BackHandler(enabled = selected.isNotEmpty()) { selected = emptySet() }

    // Kind of scan for the next New AR scan, remembered: 0 Indoor, 1 Outdoor, 2 Flat, 3 Close-up.
    val prefs = remember { appContext.getSharedPreferences("scan", android.content.Context.MODE_PRIVATE) }
    var kind by remember { mutableIntStateOf(prefs.getInt("kind", 0)) }
    var stills by remember { mutableStateOf(prefs.getBoolean("stills", false)) }
    if (selected.isEmpty()) {
        Button(onClick = { onNewScan(kind == 1, kind == 2, stills, kind == 3) }, modifier = Modifier.fillMaxWidth().height(64.dp)) {
            Icon(Icons.Filled.ViewInAr, null)
            Spacer(Modifier.width(8.dp))
            Text("New AR scan")
        }
        Spacer(Modifier.height(8.dp))
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            listOf("Indoor", "Outdoor", "Flat", "Close-up").forEachIndexed { i, label ->
                SegmentedButton(
                    selected = kind == i,
                    onClick = { kind = i; prefs.edit().putInt("kind", i).apply() },
                    shape = SegmentedButtonDefaults.itemShape(i, 4),
                ) { Text(label) }
            }
        }
        Text(
            when (kind) {
                1 -> "Outside: rocks, trees, ruins, building walls; depth out to 8 m (indoor stops at 5 m)"
                2 -> "Rooms, shown as walls, floor and ceiling only, snapped flat (can be changed later)"
                3 -> "Small things, from 8 inches to 5 feet away: bark, miniatures, plants. Go round slowly; best with Memap Desktop"
                else -> "Rooms: depth out to 5 m"
            },
            color = Ui.Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp),
        )
        // Full-size stills alongside the keyframes, for sharper splats from Memap Desktop (ar/StillCamera.kt).
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("12 MP stills")
                Text(
                    "For sharper splats from Memap Desktop: a full-size photo every 2 s (~75 MB a minute)",
                    color = Ui.Muted, style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(checked = stills, onCheckedChange = { stills = it; prefs.edit().putBoolean("stills", it).apply() })
        }
        OutlinedButton(onClick = onEndoscope, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) { Text("Endoscope video (USB-C)") }
    } else {
        // Selection bar, in place of the New scan button.
        Row(
            Modifier.fillMaxWidth().height(64.dp).clip(RoundedCornerShape(8.dp)).background(Ui.Selected).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { selected = emptySet() }) { Icon(Icons.Filled.Close, "Cancel", tint = Color.White) }
            Text("${selected.size} selected", color = Color.White, modifier = Modifier.weight(1f))
            TextButton(onClick = { editing = GroupEdit.NewFromSelection }) { Text("Group") }
            if (scans.any { it.id in selected && it.groupId != null }) {
                TextButton(onClick = {
                    val ids = selected
                    selected = emptySet()
                    change { scanStore.setGroup(ids, null) }
                }) { Text("Ungroup") }
            }
            TextButton(onClick = { makeSplats = true }) { Text("Splats") }
            TextButton(onClick = { confirmDelete = true }) { Text("Delete") }
        }
    }
    Spacer(Modifier.height(16.dp))
    if (scans.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                "No scans yet.\nTap New AR scan and walk slowly round the room. One scan per room or side of a building works best.",
                color = Ui.Muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(24.dp),
            )
        }
        return
    }

    // Groups first (newest activity first), then scans in no group.
    val byGroup = scans.groupBy { sc -> groups.firstOrNull { it.id == sc.groupId } }
    val orderedGroups = byGroup.keys.filterNotNull().sortedByDescending { g -> byGroup.getValue(g).maxOf { it.created } }
    val loose = byGroup[null].orEmpty()
    if (selected.isEmpty()) {
        Text("Long-press scans to select them, then group them.", color = Ui.Muted, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(8.dp))
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (g in orderedGroups) {
            item(key = "group:${g.id}") {
                Row(
                    Modifier.fillMaxWidth().clickable { editing = GroupEdit.Existing(g) }.padding(top = 8.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(14.dp).clip(CircleShape).background(Color(g.color)))
                    Spacer(Modifier.width(8.dp))
                    Text(g.name, color = Color.White, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    Text("${byGroup.getValue(g).size} scans", color = Ui.Muted, style = MaterialTheme.typography.bodySmall)
                }
            }
            items(byGroup.getValue(g), key = { it.id }) { sc -> ScanRow(scanStore, sc, Color(g.color), sc.id in selected, selected.isNotEmpty(), onOpenScan) { selected = selected.toggle(sc.id) } }
        }
        if (orderedGroups.isNotEmpty() && loose.isNotEmpty()) {
            item(key = "loose") {
                Text("Not grouped", color = Ui.Muted, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
            }
        }
        items(loose, key = { it.id }) { sc -> ScanRow(scanStore, sc, null, sc.id in selected, selected.isNotEmpty(), onOpenScan) { selected = selected.toggle(sc.id) } }
    }

    if (confirmDelete) {
        val n = selected.size
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(if (n == 1) "Delete this scan?" else "Delete $n scans?") },
            text = { Text("Their pins and maps are deleted. Photos taken during them stay in the Photos tab.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    val ids = selected
                    selected = emptySet()
                    ids.forEach { SplatJobs.cancel(appContext, it) }
                    change { ids.forEach { scanStore.delete(it) }; scanStore.setGroup(emptyList(), null) }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }

    if (makeSplats) {
        val ids = selected.toList()
        MakeSplatsDialog(ids, if (ids.size == 1) "this scan" else "these ${ids.size} scans", onDismiss = {
            makeSplats = false
            selected = emptySet()
        })
    }

    editing?.let { mode ->
        GroupDialog(
            mode = mode,
            groups = groups,
            count = selected.size,
            onDismiss = { editing = null },
            onSave = { group ->
                editing = null
                if (mode is GroupEdit.Existing) {
                    change { scanStore.updateGroup(group) }
                } else {
                    val ids = selected
                    selected = emptySet()
                    change { scanStore.setGroup(ids, group) }
                }
            },
        )
    }
}

private fun Set<String>.toggle(id: String) = if (id in this) this - id else this + id

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ScanRow(store: ScanStore, sc: Scan, groupColor: Color?, isSelected: Boolean, selecting: Boolean, onOpenScan: (String) -> Unit, onToggle: () -> Unit) {
    // The middle keyframe, made into thumb.jpg the first time; scans from before keyframes get an icon.
    val thumb by produceState<ImageBitmap?>(null, sc.id) {
        value = withContext(Dispatchers.IO) {
            runCatching { store.thumbnail(sc.id)?.let { BitmapFactory.decodeFile(it.path)?.asImageBitmap() } }.getOrNull()
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (isSelected) Ui.Selected else Ui.Panel)
            .combinedClickable(onClick = { if (selecting) onToggle() else onOpenScan(sc.id) }, onLongClick = onToggle)
            .height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Colour code of the scan's group.
        Box(Modifier.width(6.dp).fillMaxHeight().background(groupColor ?: Color.Transparent))
        val pic = Modifier.padding(start = 8.dp).size(56.dp).clip(RoundedCornerShape(6.dp)).background(Ui.Raised)
        val img = thumb
        if (img != null) Image(img, null, pic, contentScale = ContentScale.Crop)
        else Box(pic, contentAlignment = Alignment.Center) { Icon(Icons.Filled.ViewInAr, null, tint = Ui.Muted) }
        Column(Modifier.weight(1f).padding(12.dp)) {
            Text(sc.name, color = Color.White, style = MaterialTheme.typography.titleMedium, maxLines = 1)
            Text(
                "${sc.pins.size} pins \u00b7 ${sc.photos.size} photos \u00b7 " +
                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(sc.created)),
                color = Ui.Soft,
                style = MaterialTheme.typography.bodySmall,
            )
            splatListLabel(sc.id)?.let { StatusChip(it) }
        }
        if (isSelected) Icon(Icons.Filled.CheckCircle, "Selected", tint = Ui.Accent, modifier = Modifier.padding(12.dp))
    }
}

/** A small rounded label for the splat state: green when ready, red when it failed, accent otherwise. */
@Composable
private fun StatusChip(text: String) {
    val color = when {
        text.startsWith("Splats ready") -> Ui.Good
        text.contains("failed", ignoreCase = true) -> Ui.Bad
        else -> Ui.Accent
    }
    Text(
        text,
        Modifier.padding(top = 4.dp).border(1.dp, color.copy(alpha = 0.6f), RoundedCornerShape(10.dp)).padding(horizontal = 8.dp, vertical = 2.dp),
        color = color,
        style = MaterialTheme.typography.labelSmall,
        maxLines = 1,
    )
}

@Composable
private fun GroupDialog(mode: GroupEdit, groups: List<ScanGroup>, count: Int, onDismiss: () -> Unit, onSave: (ScanGroup) -> Unit) {
    val start = (mode as? GroupEdit.Existing)?.group
    var name by remember { mutableStateOf(start?.name ?: "") }
    var color by remember { mutableIntStateOf(start?.color ?: groupColors[groups.size % groupColors.size]) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (start != null) "Edit group" else if (count == 1) "Group 1 scan" else "Group $count scans") },
        text = {
            Column {
                if (start == null && groups.isNotEmpty()) {
                    Text("Add to an existing group, or type a new name:", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        groups.forEach { g ->
                            AssistChip(
                                onClick = { name = g.name; color = g.color },
                                label = { Text(g.name) },
                                leadingIcon = { Box(Modifier.size(10.dp).clip(CircleShape).background(Color(g.color))) },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text("Group name") })
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    groupColors.forEach { c ->
                        Box(
                            Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(Color(c))
                                .border(if (c == color) 3.dp else 0.dp, Color.White, CircleShape)
                                .clickable { color = c },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = {
                val n = name.trim()
                // Same name as an existing group: add to that group (and take the chosen colour).
                val base = start ?: groups.firstOrNull { it.name.equals(n, ignoreCase = true) }
                onSave(base?.copy(name = n, color = color) ?: ScanGroup(UUID.randomUUID().toString(), n, color))
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Thumb(store: PhotoStore, doc: PhotoDoc) {
    val img by produceState<ImageBitmap?>(null, doc, AppState.thumbsVersion) {
        value = withContext(Dispatchers.IO) {
            BitmapFactory.decodeFile(store.thumbFile(doc.id).path)?.asImageBitmap()
        }
    }
    val modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(8.dp)).background(Color.DarkGray)
    val bmp = img
    if (bmp != null) Image(bmp, null, modifier, contentScale = ContentScale.Crop) else Box(modifier) { Spacer(Modifier.size(1.dp)) }
}
