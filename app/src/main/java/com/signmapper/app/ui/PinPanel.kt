package com.signmapper.app.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.signmapper.app.data.Pin
import com.signmapper.app.measure.Measure

/**
 * Value, note and colour for a pin, with voice entry. [onChange] gets every edit.
 * Used by the live AR screen and the scan viewer.
 */
@Composable
fun PinPanel(pin: Pin, onChange: (Pin) -> Unit, onDelete: () -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    var voiceNonce by remember { mutableIntStateOf(0) }
    // Read the newest pin when a voice result comes back, not the one captured at launch.
    val latest by androidx.compose.runtime.rememberUpdatedState(pin)
    var listeningFor by remember { mutableStateOf<String?>(null) }

    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val target = listeningFor
        listeningFor = null
        val heard = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        if (r.resultCode != Activity.RESULT_OK || heard.isNullOrEmpty() || target == null) return@rememberLauncherForActivityResult
        val p = latest
        if (target == "value") {
            val hit = Measure.parseInches(heard)
            if (hit == null) {
                Toast.makeText(context, "No number in “${heard[0]}”", Toast.LENGTH_LONG).show()
            } else {
                onChange(p.copy(inches = hit.second))
                voiceNonce++
                Toast.makeText(context, "“${hit.first}” → ${Measure.formatInches(hit.second)}", Toast.LENGTH_SHORT).show()
            }
        } else {
            val text = Measure.convertNote(heard[0])
            onChange(p.copy(note = if (p.note.isBlank()) text else p.note.trimEnd() + " " + text))
        }
    }

    fun listen(target: String) {
        listeningFor = target
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_PROMPT, if (target == "value") "Say the measurement" else "Say the note")
        }
        try {
            speech.launch(intent)
        } catch (e: ActivityNotFoundException) {
            listeningFor = null
            Toast.makeText(context, "Voice typing isn't available on this phone", Toast.LENGTH_LONG).show()
        }
    }

    Surface(color = Color(0xEE2A2A2A)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { listen("note") }, modifier = Modifier.height(52.dp)) {
                    Icon(Icons.Filled.Mic, null)
                    Spacer(Modifier.width(6.dp))
                    Text("Note")
                }
                Spacer(Modifier.width(8.dp))
                OutlinedTextField(
                    value = pin.note,
                    onValueChange = { onChange(pin.copy(note = it)) },
                    label = { Text("Note") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { listen("value") }) { Icon(Icons.Filled.Mic, "Speak measurement", tint = Color.White) }
                var typed by remember(pin.id, voiceNonce) { mutableStateOf(pin.inches?.let { Measure.formatNumber(it) } ?: "") }
                OutlinedTextField(
                    value = typed,
                    onValueChange = { t ->
                        typed = t
                        if (t.isBlank()) onChange(pin.copy(inches = null))
                        else Measure.parseInches(t)?.let { onChange(pin.copy(inches = it)) }
                    },
                    label = { Text("Inches (optional)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, "Delete pin", tint = Color(0xFFFF8A80)) }
                IconButton(onClick = { focus.clearFocus(); onDone() }) { Icon(Icons.Filled.Check, "Done", tint = Color.White) }
            }
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                palette.forEach { c ->
                    Box(
                        Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(Color(c))
                            .border(if (c == pin.color) 3.dp else 1.dp, if (c == pin.color) Color.White else Color.Gray, CircleShape)
                            .clickable { onChange(pin.copy(color = c)) }
                    )
                }
            }
        }
    }
}

/** "42.375" · note", for pin labels. */
fun pinLabel(p: Pin): String =
    listOfNotNull(p.inches?.let { Measure.formatInches(it) }, p.note.takeIf { it.isNotBlank() }).joinToString(" · ")
