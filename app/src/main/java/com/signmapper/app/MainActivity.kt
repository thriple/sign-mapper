package com.signmapper.app

import com.signmapper.app.ui.MemapTheme
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.signmapper.app.ar.LiveScan
import com.signmapper.app.ar.ScanScreen
import com.signmapper.app.data.PhotoDoc
import com.signmapper.app.data.PhotoStore
import com.signmapper.app.data.ScanStore
import com.signmapper.app.map.ScanViewerScreen
import com.signmapper.app.scope.EndoscopeScreen
import com.signmapper.app.ui.EditorScreen
import com.signmapper.app.ui.HomeScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.signmapper.app.splat.SplatJobs
import androidx.compose.runtime.LaunchedEffect

/** App-wide state that outlives a screen. */
object AppState {
    /** Disk writes run here, one at a time and in order, and are not cancelled by leaving a screen. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val io = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    /**
     * Scans being processed after Done: false while their last saves are still queued, true while
     * refining, cleaning and fusing (the viewer shows them as they are meanwhile, view-only).
     */
    val processing = mutableStateMapOf<String, Boolean>()

    /** Bumped when thumbnails change, so the photo list reloads. */
    var thumbsVersion by mutableIntStateOf(0)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { App() }
    }
}

@Composable
private fun App() {
    val context = LocalContext.current
    val store = remember { PhotoStore(context.applicationContext) }
    val scanStore = remember { ScanStore(context.applicationContext) }
    val scope = rememberCoroutineScope()
    // Screens, top-most first: the photo editor, a live AR scan, the scan viewer, home.
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    var live by remember { mutableStateOf<LiveScan?>(null) }
    var viewScanId by rememberSaveable { mutableStateOf<String?>(null) }
    var endoscope by rememberSaveable { mutableStateOf(false) }
    // Home tab (Photos / Scans), kept here so it survives trips into other screens.
    var homeTab by rememberSaveable { mutableIntStateOf(0) }
    val saved = rememberSaveableStateHolder()
    var pendingCapture by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    // Splat training statuses and queue (the worker restarts itself if scans are still queued).
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            SplatJobs.loadPrefs(context.applicationContext)
            SplatJobs.load(context.applicationContext)
        }
    }

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_LONG).show()

    // Both the camera app and AR need the camera permission (it is declared for AR).
    var afterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val next = afterPermission
        afterPermission = null
        if (granted) next?.invoke() else toast("The camera permission is needed for photos and scans")
    }
    fun withCamera(action: () -> Unit) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            afterPermission = action
            permission.launch(Manifest.permission.CAMERA)
        }
    }

    fun importAndOpen(load: () -> PhotoDoc) {
        busy = true
        scope.launch {
            val doc = withContext(Dispatchers.IO) { runCatching(load) }
            busy = false
            doc.onSuccess { openId = it.id }.onFailure { toast("Couldn't load that photo: ${it.message}") }
        }
    }

    val take = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = pendingCapture?.let(::File)
        pendingCapture = null
        if (ok && f != null && f.length() > 0) {
            importAndOpen {
                // Keep the untouched original in the gallery too, as the phone camera would.
                store.copyFileToGallery(f, "Memap/Originals")
                store.importPhoto(f).also { f.delete() }
            }
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri != null) importAndOpen { store.importPhoto(uri) }
    }

    val takePhoto: () -> Unit = {
        withCamera {
            val dir = File(context.cacheDir, "captures").apply { mkdirs() }
            val f = File(dir, "cap_${System.currentTimeMillis()}.jpg")
            pendingCapture = f.path
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", f)
            try {
                take.launch(uri)
            } catch (e: ActivityNotFoundException) {
                toast("No camera app found")
            }
        }
    }
    val pickPhoto: () -> Unit = {
        pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }
    val newScan: (Boolean, Boolean, Boolean, Boolean) -> Unit = { outdoor, flat, stills, closeUp ->
        withCamera {
            scope.launch {
                val scan = withContext(Dispatchers.IO) { scanStore.create(outdoor, flat, stills, closeUp) }
                live = LiveScan(scan, scanStore)
            }
        }
    }

    MemapTheme {
        Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
            val id = openId
            val liveScan = live
            val viewId = viewScanId
            when {
                id != null -> key(id) {
                    EditorScreen(store, id, onBack = { openId = null }, onNewPhoto = takePhoto)
                }
                liveScan != null -> ScanScreen(
                    live = liveScan,
                    photoStore = store,
                    onPhotoTaken = { openId = it },
                    onFinish = {
                        val kept = liveScan.finish()
                        live = null
                        viewScanId = if (kept) liveScan.scan.id else null
                    },
                )
                viewId != null -> key(viewId) {
                    // Keeps the viewer's choices (Plan/3D, Linked, Trim, colours) while a photo is open.
                    saved.SaveableStateProvider("viewer:$viewId") {
                        ScanViewerScreen(scanStore, store, viewId, onBack = { viewScanId = null }, onOpenPhoto = { openId = it })
                    }
                }
                endoscope -> EndoscopeScreen(onBack = { endoscope = false })
                else -> HomeScreen(
                    store, scanStore,
                    onOpen = { openId = it },
                    onTakePhoto = takePhoto,
                    onPickPhoto = pickPhoto,
                    onNewScan = newScan,
                    onEndoscope = { withCamera { endoscope = true } },
                    onOpenScan = { viewScanId = it },
                    tab = homeTab,
                    onTab = { homeTab = it },
                )
            }
            if (busy) CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
    }
}
