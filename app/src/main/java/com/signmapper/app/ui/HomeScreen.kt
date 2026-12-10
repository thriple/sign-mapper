package com.signmapper.app.ui

import android.graphics.BitmapFactory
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.signmapper.app.AppState
import com.signmapper.app.data.PhotoDoc
import com.signmapper.app.data.PhotoStore
import com.signmapper.app.data.Scan
import com.signmapper.app.data.ScanStore
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    store: PhotoStore,
    scanStore: ScanStore,
    onOpen: (String) -> Unit,
    onTakePhoto: () -> Unit,
    onPickPhoto: () -> Unit,
    onNewScan: () -> Unit,
    onOpenScan: (String) -> Unit,
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var docs by remember { mutableStateOf<List<PhotoDoc>>(emptyList()) }
    var reload by remember { mutableStateOf(0) }
    var confirmDelete by remember { mutableStateOf<PhotoDoc?>(null) }

    LaunchedEffect(AppState.thumbsVersion, reload) {
        docs = withContext(Dispatchers.IO) { store.list() }
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text("Sign Mapper", style = MaterialTheme.typography.headlineMedium, color = Color.White)
        Spacer(Modifier.height(8.dp))
        TabRow(selectedTabIndex = tab, containerColor = Color.Transparent) {
            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Photos") })
            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Scans") })
        }
        Spacer(Modifier.height(16.dp))
        if (tab == 1) {
            ScansTab(scanStore, onNewScan, onOpenScan)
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
                Text("No photos yet", color = Color.Gray)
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
                        Text(
                            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(doc.created)) +
                                "  ·  ${doc.marks.size} marks",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.LightGray,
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ScansTab(scanStore: ScanStore, onNewScan: () -> Unit, onOpenScan: (String) -> Unit) {
    var scans by remember { mutableStateOf<List<Scan>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }
    var confirmDelete by remember { mutableStateOf<Scan?>(null) }
    LaunchedEffect(reload) { scans = withContext(Dispatchers.IO) { scanStore.list() } }

    Button(onClick = onNewScan, modifier = Modifier.fillMaxWidth().height(64.dp)) {
        Icon(Icons.Filled.ViewInAr, null)
        Spacer(Modifier.width(8.dp))
        Text("New AR scan")
    }
    Spacer(Modifier.height(16.dp))
    if (scans.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("No scans yet. One scan per room or side of a building works best.", color = Color.Gray)
        }
        return
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(scans, key = { it.id }) { sc ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF1E1E1E))
                    .combinedClickable(onClick = { onOpenScan(sc.id) }, onLongClick = { confirmDelete = sc })
                    .padding(12.dp)
            ) {
                Text(sc.name, color = Color.White, style = MaterialTheme.typography.titleMedium)
                Text(
                    "${sc.pins.size} pins \u00b7 ${sc.photos.size} photos \u00b7 " +
                        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(sc.created)),
                    color = Color.LightGray,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }

    confirmDelete?.let { sc ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete this scan?") },
            text = { Text("Its pins and map are deleted. Photos taken during it stay in the Photos tab.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    AppState.io.launch {
                        scanStore.delete(sc.id)
                        withContext(Dispatchers.Main) { reload++ }
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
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
