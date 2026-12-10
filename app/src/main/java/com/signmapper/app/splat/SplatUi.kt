package com.signmapper.app.splat

import com.signmapper.app.ui.Ui
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

/**
 * The viewer's splat row: Make splats, progress with Cancel, or the result with Redo.
 * Shown only for scans with keyframes.
 */
@Composable
fun SplatBar(scanId: String, scanName: String) {
    val context = LocalContext.current
    val status = SplatJobs.statuses[scanId]
    var asking by remember { mutableStateOf(false) }
    var askingMore by remember { mutableStateOf(false) }
    var confirmCancel by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                status?.label() ?: "Splats: photo-real 3D, trained on the phone",
                Modifier.weight(1f),
                color = when (status?.state) {
                    SplatState.FAILED -> Ui.Bad
                    SplatState.DONE -> Ui.Good
                    null -> Ui.Muted
                    else -> Color.White
                },
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
            )
            when (status?.state) {
                null, SplatState.FAILED -> TextButton(onClick = { asking = true }) { Text("Make splats") }
                SplatState.PAUSED -> {
                    TextButton(onClick = { SplatJobs.start(context, listOf(scanId), SplatJobs.onlyWhileCharging) }) { Text("Resume") }
                    TextButton(onClick = { confirmCancel = true }) { Text("Cancel") }
                }
                SplatState.DONE -> {
                    TextButton(onClick = { askingMore = true }) { Text("Train more") }
                    TextButton(onClick = { asking = true }) { Text("Redo") }
                }
                else -> TextButton(onClick = { confirmCancel = true }) { Text("Cancel") }
            }
        }
        if (status?.state == SplatState.TRAINING || status?.state == SplatState.PAUSED) {
            LinearProgressIndicator(progress = { status.fraction }, modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp))
        }
    }

    if (asking) MakeSplatsDialog(listOf(scanId), scanName, onDismiss = { asking = false })
    if (askingMore) MakeSplatsDialog(listOf(scanId), scanName, more = true, onDismiss = { askingMore = false })
    if (confirmCancel) {
        AlertDialog(
            onDismissRequest = { confirmCancel = false },
            title = { Text("Stop making splats?") },
            text = { Text("Training for $scanName stops and its progress is discarded.") },
            confirmButton = { TextButton(onClick = { SplatJobs.cancel(context, scanId); confirmCancel = false }) { Text("Stop") } },
            dismissButton = { TextButton(onClick = { confirmCancel = false }) { Text("Keep going") } },
        )
    }
}

/** Asks "now or while charging" and queues the scans. Also asks for the notification permission. */
@Composable
fun MakeSplatsDialog(scanIds: List<String>, title: String, more: Boolean = false, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var charging by remember { mutableStateOf(SplatJobs.onlyWhileCharging) }
    var choice by remember { mutableStateOf(SplatJobs.MINUTES.indexOf(SplatJobs.minutes).coerceAtLeast(0)) }
    val minutes = SplatJobs.MINUTES[choice]
    val steps = SplatJobs.stepsFor(context, minutes)
    val notifyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (more) "Train more" else "Make splats") },
        text = {
            Column {
                Text(
                    if (more) "Keeps training the splats of $title from where they are, adding detail. " +
                        "The current splats stay until it finishes; cancelling keeps them."
                    else "Trains a photo-real 3D view of $title from its scan frames, on the phone. " +
                        "It runs in the background, one scan at a time, and takes a few minutes per scan. " +
                        "If it's interrupted, it picks up where it left off.",
                )
                Text(
                    (if (more) "Extra training: about " else "Training time: about ") +
                        "${formatMinutes(minutes)} per scan ($steps steps)",
                    modifier = Modifier.padding(top = 12.dp),
                )
                Slider(
                    value = choice.toFloat(),
                    onValueChange = { choice = it.roundToInt() },
                    valueRange = 0f..(SplatJobs.MINUTES.size - 1).toFloat(),
                    steps = SplatJobs.MINUTES.size - 2,
                )
                Text(
                    "Longer gives sharper detail where you pointed the camera. Views from places you didn't stand " +
                        "improve less. The time is an estimate from this phone's last run.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = charging, onCheckedChange = { charging = it })
                    Text("Only while charging")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                if (more) scanIds.forEach { SplatJobs.trainMore(context, it, charging, minutes) }
                else SplatJobs.start(context, scanIds, charging, minutes)
                onDismiss()
            }) { Text("Start") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** One line for the scan list, or null if the scan has no splat job. */
@Composable
fun splatListLabel(scanId: String): String? = SplatJobs.statuses[scanId]?.shortLabel()

private fun formatMinutes(m: Float): String =
    if (m < 1f) "under a minute" else if (m % 1f == 0f) "${m.toInt()} min" else "$m min"
