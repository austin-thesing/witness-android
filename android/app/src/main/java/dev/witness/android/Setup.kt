@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.witness.android

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.witness.android.sound.SoundRecorder
import kotlinx.coroutines.delay
import kotlin.math.*

@Composable
fun SoundStage(c: CaptureController) {
    val history = remember(c.began) { mutableStateListOf<Float>() }
    LaunchedEffect(c.recording) {
        while (c.recording) {
            if (history.size >= 84) history.removeAt(0)
            history.add(sqrt(c.peak))
            delay(85)
        }
    }
    Column(Modifier.fillMaxSize().background(Base).padding(26.dp).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(c.soundKind.label, fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text("WAV   48 kHz   16-bit   Mono", fontFamily = Mono, color = Muted, fontSize = 12.sp)
        Spacer(Modifier.height(30.dp))
        Canvas(Modifier.fillMaxWidth().height(110.dp)) {
            val spacing = size.width / 84
            for (index in 0 until 84) {
                val x = spacing * (index + .5f)
                val v = history.getOrNull(index + history.size - 84)
                val h = max(1.dp.toPx(), (v ?: 0f) * size.height / 2)
                drawLine(if (v == null) Muted else Ink, Offset(x, center.y - h), Offset(x, center.y + h), spacing * .60f)
            }
        }
        Spacer(Modifier.height(24.dp))
        Meter(if (c.recording) c.peak else 0f, Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            listOf("−60", "−48", "−36", "−24", "−12", "0 dB").forEach {
                Text(it, fontFamily = Mono, fontSize = 10.sp, color = Muted)
            }
        }
        Spacer(Modifier.height(36.dp))
        Text(when (c.soundKind) {
            SoundRecorder.Kind.ROOM_TONE -> "Hold still and record the quiet set for 30 seconds."
            SoundRecorder.Kind.WILD -> "Record isolated dialogue, ambience or a sound effect."
            SoundRecorder.Kind.CLAP -> "Clap once, then keep recording until the echo fades."
        }, style = MaterialTheme.typography.bodyMedium, color = Muted, textAlign = TextAlign.Center)
    }
}

@Composable
fun Meter(peak: Float, modifier: Modifier) {
    Canvas(modifier.height(8.dp)) {
        val db = 20 * log10(peak.coerceAtLeast(.001f))
        val step = size.width / 40
        for (i in 0 until 40) {
            val x = step * (i + .5f)
            val color = when {
                i >= (db + 60) * 40 / 60 -> Line
                i == 39 -> Tally
                i >= 34 -> Warn
                else -> Color(0xFF5CD787)
            }
            drawLine(color, Offset(x, 0f), Offset(x, size.height), step * .8f)
        }
    }
}

@Composable
private fun Drawer(title: String, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Panel, shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 22.dp).imePadding()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Tool(Icons.Outlined.Close, "Close", onClick = dismiss)
            }
            Spacer(Modifier.height(16.dp))
            content()
            Spacer(Modifier.height(30.dp))
        }
    }
}

@Composable
private fun Pick(label: String, content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), fontSize = 15.sp)
        Row(Modifier.widthIn(max = 224.dp).horizontalScroll(rememberScrollState()), content = content)
    }
}

@Composable
private fun Toggle(label: String, set: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Switch) { change(!set) },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, fontSize = 15.sp)
        Switch(set, onCheckedChange = change)
    }
}

@Composable
fun SetupSheet(c: CaptureController, monitor: Monitor, onMonitor: (Monitor) -> Unit,
               micGranted: Boolean, micRequest: () -> Unit, dismiss: () -> Unit) {
    val opt = c.capabilities
    val v = c.settings
    val ctrl = c.controls
    Drawer("${c.mode.label} settings", dismiss) {
        if (c.mode == Mode.TAKE) {
            if (c.trackedTake) {
                val format = c.arFormat?.let { "${it.width} × ${it.height}  ·  ${it.fps} fps  ·  H.264" }
                Text(c.tracking.title, fontWeight = FontWeight.SemiBold)
                Text(format ?: "ARCore selects the available video size and frame rate.", color = Muted)
            } else {
                Pick("Resolution") {
                    opt?.sizes?.forEach { s ->
                        Option(videoLabel(s.height), opt.video == s) { c.settings = v.copy(height = s.height) }
                    }
                }
                Pick("Frame rate") {
                    opt?.rates?.forEach { fps -> Option("$fps", opt.fps == fps) { c.settings = v.copy(fps = fps) } }
                }
                Pick("Codec") {
                    Option("H.264", !v.hevc) { c.settings = v.copy(hevc = false) }
                    Option("HEVC", v.hevc) { c.settings = v.copy(hevc = true) }
                }
            }
            Toggle("Record microphone", v.mic) {
                c.settings = v.copy(mic = it)
                if (it && !micGranted) micRequest()
            }
            HorizontalDivider(color = Line)
        }
        if ((c.mode == Mode.TAKE && !c.trackedTake) || c.mode == Mode.PLATE) {
            if (opt != null && opt.ev.first < opt.ev.last && opt.step > 0) {
                Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Exposure compensation", fontSize = 15.sp)
                    Text("${(ctrl.ev * opt.step).short()} EV", fontFamily = Mono, color = Muted)
                }
                Slider(ctrl.ev.toFloat(), { c.adjust(ctrl.copy(ev = it.roundToInt())) },
                    valueRange = opt.ev.first.toFloat()..opt.ev.last.toFloat(),
                    steps = (opt.ev.last - opt.ev.first - 1).coerceIn(0, 64))
            }
            if (opt?.canLock == true) Toggle("Lock exposure", ctrl.locked) { c.adjust(ctrl.copy(locked = it)) }
            if (opt != null && opt.maxDiopters > 0) {
                Toggle("Manual focus", ctrl.focus != null) {
                    c.adjust(ctrl.copy(focus = if (it) 0f else null))
                }
                ctrl.focus?.let { focus ->
                    val distance = when {
                        focus == 0f -> "∞"
                        opt.calibratedFocus -> "${(1 / focus).short()} m"
                        else -> "${(100 * focus / opt.maxDiopters).roundToInt()}%"
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Far", color = Muted)
                        Text(distance, fontFamily = Mono)
                        Text("Near", color = Muted)
                    }
                    Slider(focus, { c.adjust(ctrl.copy(focus = it)) }, valueRange = 0f..opt.maxDiopters)
                }
            }
            if (opt?.flash == true) Toggle("Torch", ctrl.torch) { c.adjust(ctrl.copy(torch = it)) }
            HorizontalDivider(color = Line)
            Toggle("Grid", monitor.grid) { onMonitor(monitor.copy(grid = it)) }
            Toggle("2.39:1 frame guides", monitor.guides) { onMonitor(monitor.copy(guides = it)) }
            Toggle("Luma histogram", monitor.histogram) { onMonitor(monitor.copy(histogram = it)) }
            Toggle("Zebras at 95%", monitor.zebra) { onMonitor(monitor.copy(zebra = it)) }
        }
        if (c.mode == Mode.SCAN) {
            Toggle("Capture depth when available", c.scanDepth) { depth ->
                c.scanDepth = depth
                c.scanReady = false
                c.scanHasImage = false
                c.problem = null
                c.retry++
            }
            HorizontalDivider(color = Line)
            Text("How to scan", Modifier.padding(top = 18.dp), fontWeight = FontWeight.SemiBold)
            Text("1. Aim at a bright surface with clear edges.\n2. Move slowly sideways until tracking is ready.\n3. Tap record and move around the subject. Watch the depth map count before you stop.",
                Modifier.padding(top = 10.dp), lineHeight = 23.sp, fontSize = 15.sp)
        }
        Spacer(Modifier.height(12.dp))
        Text(when (c.mode) {
            Mode.TAKE -> when (c.tracking) {
                TakeTracking.OFF -> "Standard records video, camera settings and motion. Choose + Depth for the rear camera and surroundings or + Face for a selfie with a 3D face mesh."
                TakeTracking.DEPTH -> "Move sideways in good light until Depth ready appears. Keep moving slowly. The rear camera saves video, the camera path and available depth maps together. Check the map count before stopping."
                TakeTracking.FACE -> "Keep one face in view. The front camera saves video and a 3D face mesh together. It cannot measure the room. Face geometry stays in your recording and is included in exports."
            }
            Mode.PLATE -> "Capture a full-resolution JPEG of the empty set, up to 16 MP. Guides and scopes stay out of the image."
            Mode.AUDIO -> "Record a single microphone to a 48 kHz, 16-bit mono WAV. Place markers with the flag during recording."
            Mode.SCAN -> "Scan saves a 3D camera path, feature points and an AR reference video when available. Depth needs movement and good light. Each scan has its own origin and is separate from Take."
        }, color = Muted, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(12.dp))
        Text("${android.os.Build.MODEL}  ·  ${bytes(c.root.parentFile!!.usableSpace)} free", color = Muted,
            fontFamily = Mono, fontSize = 12.sp)
    }
}

@Composable
fun SlateSheet(c: CaptureController, dismiss: () -> Unit) {
    var scene by remember { mutableStateOf(c.slate.scene) }
    var shot by remember { mutableStateOf(c.slate.shot) }
    var take by remember { mutableStateOf(c.slate.take.toString()) }
    var notes by remember { mutableStateOf(c.slate.notes) }
    Drawer("Slate", dismiss) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(scene, { scene = it.take(12) }, Modifier.weight(1f), label = { Text("Scene") }, singleLine = true)
            OutlinedTextField(shot, { shot = it.take(12) }, Modifier.weight(1f), label = { Text("Shot") }, singleLine = true)
            OutlinedTextField(take, { take = it.filter(Char::isDigit).take(5) }, Modifier.weight(1f),
                label = { Text("Take") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        }
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(notes, { notes = it.take(2000) }, Modifier.fillMaxWidth(), label = { Text("Notes") },
            minLines = 3, maxLines = 6)
        Spacer(Modifier.height(16.dp))
        Text("The take number advances after each video.", color = Muted, fontSize = 14.sp)
        Spacer(Modifier.height(24.dp))
        Button({
            c.editSlate(Slate(scene.trim(), shot.trim(), take.toInt(), notes.trim()))
            dismiss()
        }, Modifier.fillMaxWidth().height(50.dp), enabled = scene.isNotBlank() && shot.isNotBlank() && (take.toIntOrNull() ?: 0) > 0) {
            Text("Save slate")
        }
    }
}
