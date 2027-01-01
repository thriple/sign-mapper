package com.signmapper.app.scope

import android.content.Intent
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import com.signmapper.app.ui.Ui
import kotlinx.coroutines.delay

/** Live picture of a USB-C endoscope, with Record. The clips are ordinary videos for Memap Desktop. */
@Composable
fun EndoscopeScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var camera by remember { mutableStateOf<EndoscopeCamera?>(null) }
    // The camera is let go whenever the app is in the background.
    LifecycleStartEffect(Unit) {
        val c = EndoscopeCamera(context.applicationContext)
        camera = c
        onStopOrDispose {
            camera = null
            c.release()
        }
    }
    BackHandler(onBack = onBack)
    val cam = camera
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val size = cam?.size
        if (cam != null && cam.state == EndoscopeCamera.State.Live && size != null) {
            AndroidView(
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        keepScreenOn = true
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(h: SurfaceHolder) {}
                            override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hgt: Int) = cam.show(h.surface)
                            override fun surfaceDestroyed(h: SurfaceHolder) = cam.hide(h.surface)
                        })
                    }
                },
                modifier = Modifier.align(Alignment.Center).aspectRatio(size.width.toFloat() / size.height),
            )
        } else {
            Column(Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    when (cam?.state) {
                        EndoscopeCamera.State.Opening -> "Opening the endoscope. Allow Memap to use it if asked."
                        EndoscopeCamera.State.Refused -> "Memap needs your permission to use the endoscope."
                        EndoscopeCamera.State.Failed -> "The endoscope didn't open. Close other camera apps, or unplug it and plug it in again."
                        else -> "Plug the endoscope into the USB-C port."
                    },
                    color = Ui.Soft, textAlign = TextAlign.Center,
                )
                if (cam != null && (cam.state == EndoscopeCamera.State.Refused || cam.state == EndoscopeCamera.State.Failed)) {
                    TextButton(onClick = cam::retry) { Text("Try again") }
                }
            }
        }

        Row(Modifier.align(Alignment.TopStart).fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
            Text("Endoscope", color = Color.White, modifier = Modifier.weight(1f))
            if (cam != null && size != null && cam.state == EndoscopeCamera.State.Live) {
                var open by remember { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { open = true }, enabled = cam.recordingSince == null && !cam.saving) {
                        Text("${size.width} × ${size.height}, ${size.fps} fps")
                    }
                    DropdownMenu(open, onDismissRequest = { open = false }) {
                        cam.sizes.forEach { s ->
                            DropdownMenuItem(
                                text = { Text("${s.width} × ${s.height}, ${s.fps} fps") },
                                onClick = { open = false; cam.choose(s) },
                            )
                        }
                    }
                }
            }
        }

        if (cam != null) Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val since = cam.recordingSince
            val note = if (cam.saving) "Saving…" else cam.message
            if (since == null && note != null) {
                Row(
                    Modifier.clip(RoundedCornerShape(8.dp)).background(Ui.Panel).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(note, color = Color.White, modifier = Modifier.padding(vertical = 12.dp))
                    cam.lastSaved?.let { uri ->
                        TextButton(onClick = {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "video/mp4"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(send, "Share video"))
                        }) { Text("Share") }
                    }
                }
            }
            if (since != null) {
                Button(onClick = cam::stopRecording, colors = ButtonDefaults.buttonColors(containerColor = Ui.Bad)) {
                    Text("Stop  ${clock(since)}")
                }
            } else if (cam.state == EndoscopeCamera.State.Live) {
                Button(onClick = cam::record, enabled = !cam.saving) { Text("Record") }
            }
        }
    }
}

/** Minutes and seconds since [since], ticking. */
@Composable
private fun clock(since: Long): String {
    var now by remember(since) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(since) {
        while (true) {
            now = SystemClock.elapsedRealtime()
            delay(250)
        }
    }
    val s = (now - since).coerceAtLeast(0) / 1000
    return "%d:%02d".format(s / 60, s % 60)
}
