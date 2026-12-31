@file:Suppress("DEPRECATION")

package dev.witness.android

import android.Manifest
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.witness.android.sound.SoundRecorder
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.*

val Ink = Color(0xFFF2F2EF)
val Muted = Color(0xFFA1A4AA)
val Base = Color(0xFF101214)
val Panel = Color(0xFF17181A)
val Line = Color(0xFF2E3136)
val Tally = Color(0xFFFF453A)
val Warn = Color(0xFFFFCC55)
val Mono = FontFamily.Monospace

class MainActivity : ComponentActivity() {
    private lateinit var controller: CaptureController
    var installRequested = false
    private var resumed by mutableStateOf(false)
    private var camera by mutableStateOf(false)
    private var mic by mutableStateOf(false)
    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        controller = CaptureController(applicationContext)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Ink, onPrimary = Base, secondary = Muted,
                background = Color.Black, surface = Panel, onSurface = Ink, onBackground = Ink,
                surfaceContainer = Panel, outline = Line, error = Tally)) {
                Surface(Modifier.fillMaxSize(), color = Color.Black) {
                    Witness(controller)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        camera = granted(Manifest.permission.CAMERA)
        mic = granted(Manifest.permission.RECORD_AUDIO)
        resumed = true
    }

    override fun onPause() {
        controller.stop()
        resumed = false
        super.onPause()
    }

    override fun onDestroy() {
        controller.dispose()
        super.onDestroy()
    }

    @Composable
    private fun Witness(c: CaptureController) {
        var library by remember { mutableStateOf(false) }
        var review by remember { mutableStateOf<java.io.File?>(null) }
        var settings by remember { mutableStateOf(false) }
        var slate by remember { mutableStateOf(false) }
        var monitor by remember { mutableStateOf(Monitor()) }
        var prompted by remember { mutableStateOf(false) }
        var micAsked by remember { mutableStateOf(false) }
        var scanConfirmed by remember { mutableStateOf(false) }
        var takeConfirmed by remember { mutableStateOf(false) }
        val requestCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { camera = it }
        val requestMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            mic = it
            if (!it && c.mode == Mode.TAKE) {
                c.settings = c.settings.copy(mic = false)
                c.notice = "Microphone off. Takes will be silent."
            }
        }
        val windowSize = LocalWindowInfo.current.containerSize
        val landscape = windowSize.width > windowSize.height
        val rotation = windowManager.defaultDisplay.rotation
        val audio = c.mode == Mode.AUDIO
        val scan = c.mode == Mode.SCAN
        val tracked = c.trackedTake
        val ar = scan || tracked
        val confirmed = if (tracked) takeConfirmed else scanConfirmed
        val permission = if (audio) mic else camera
        val active = resumed && !library
        val enabled = when (c.mode) {
            Mode.TAKE -> if (tracked) confirmed && c.scanHasImage && c.arFormat != null else c.cameraReady
            Mode.PLATE -> c.cameraReady
            Mode.AUDIO -> mic
            Mode.SCAN -> c.scanReady && c.scanHasImage
        } && c.problem == null && permission

        LaunchedEffect(resumed, prompted) {
            if (resumed && !prompted && !camera) {
                prompted = true
                requestCamera.launch(Manifest.permission.CAMERA)
            }
        }
        LaunchedEffect(c.busy) {
            requestedOrientation = if (c.busy) ActivityInfo.SCREEN_ORIENTATION_LOCKED else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        LaunchedEffect(active) {
            if (active) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        LaunchedEffect(c.notice) {
            if (c.notice != null) {
                delay(if (c.reviewWarning) 9000 else 3600)
                c.notice = null
                c.reviewWarning = false
            }
        }
        BackHandler(c.busy) { c.stop() }
        val openSettings = { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
        val restartScan: (Boolean) -> Unit = { depth ->
            installRequested = false
            c.scanDepth = depth
            c.scanReady = false
            c.scanHasImage = false
            c.scanStatus = "Checking AR services…"
            c.problem = null
            c.retry++
        }
        val record = {
            if (c.recording) c.stop()
            else if (c.mode == Mode.TAKE && c.settings.mic && !mic) {
                micAsked = true
                requestMic.launch(Manifest.permission.RECORD_AUDIO)
            } else c.capture(rotation * 90, mic)
        }
        val askMic = {
            if (micAsked && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) openSettings()
            else { micAsked = true; requestMic.launch(Manifest.permission.RECORD_AUDIO) }
        }

        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            if (library) {
                Library(c.root, review, { c.activeBundle }) { library = false; review = null }
                return@Box
            }
            val stage: @Composable () -> Unit = {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (active && permission) {
                        key(c.mode, c.retry, if (ar) c.tracking else c.settings, landscape) {
                            when {
                                ar -> if (confirmed && c.problem == null) ScanPreview(c, this@MainActivity, rotation)
                                audio -> SoundStage(c)
                                else -> LiveCamera(c, rotation, monitor)
                            }
                        }
                    }
                    if (!permission) {
                        val needsSettings = if (audio) micAsked && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
                            else prompted && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
                        StatusPanel(if (audio) "Microphone access" else "Camera access",
                            if (audio) "Record room tone, wild tracks and claps as 48 kHz WAV files."
                            else "Allow Witness to capture takes, plates and scans. Files stay on this device until you export them.",
                            if (needsSettings) "Open settings" else if (audio) "Allow microphone" else "Allow camera") {
                            if (needsSettings) openSettings() else if (audio) askMic() else requestCamera.launch(Manifest.permission.CAMERA)
                        }
                    } else if (ar && !confirmed) {
                        ScanIntro(if (tracked) c.tracking else TakeTracking.OFF) {
                            if (tracked) takeConfirmed = true else scanConfirmed = true
                        }
                    } else if (ar && c.problem != null) {
                        ScanRecovery(c, restartScan)
                    } else if (c.problem != null) {
                        StatusPanel("Capture unavailable", c.problem.orEmpty(), "Try again") {
                            installRequested = false
                            c.problem = null
                            c.retry++
                        }
                    } else {
                        if (!audio && !ar && c.cameraReady) {
                            Readouts(c, Modifier.align(Alignment.TopCenter))
                        }
                        if (ar && active) ScanGuide(c, restartScan)
                        if (c.recording && !audio && !scan && c.settings.mic)
                            Meter(c.peak, Modifier.align(Alignment.BottomEnd).padding(14.dp).width(94.dp))
                        if (c.phase == Phase.SAVING) SmallBadge("Saving…")
                        if (c.phase == Phase.STARTING) SmallBadge(if (c.mode == Mode.PLATE) "Capturing…" else "Starting…")
                        c.notice?.let { message ->
                            if (c.reviewWarning) {
                                Row(Modifier.align(Alignment.BottomCenter).padding(12.dp).fillMaxWidth()
                                    .background(Panel, RoundedCornerShape(12.dp))
                                    .clickable {
                                        review = c.lastSaved
                                        c.notice = null
                                        c.reviewWarning = false
                                        library = true
                                    }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text("Saved with a warning", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                        Text(message, color = Warn, fontSize = 13.sp, lineHeight = 18.sp,
                                            maxLines = 3, overflow = TextOverflow.Ellipsis)
                                    }
                                    Text("Details", Modifier.padding(start = 8.dp), fontSize = 13.sp)
                                    Icon(Icons.Outlined.ChevronRight, null, Modifier.size(18.dp))
                                }
                            } else SmallBadge(message, Modifier.align(Alignment.BottomCenter).padding(12.dp))
                        }
                    }
                }
            }
            val header: @Composable () -> Unit = {
                TopBar(c, { library = true }, { slate = true }, { settings = true })
                if (c.mode == Mode.TAKE) {
                    Row(Modifier.fillMaxWidth().height(48.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                        TakeTracking.entries.forEach { type ->
                            Option(type.label, c.tracking == type, !c.busy) {
                                if (c.tracking != type) {
                                    takeConfirmed = false
                                    c.selectTracking(type)
                                }
                            }
                        }
                    }
                }
            }
            val controls: @Composable () -> Unit = {
                if (tracked) TrackingStrip(c, confirmed) else ControlStrip(c, monitor, scanConfirmed) { monitor = it }
            }
            val actions: @Composable () -> Unit = {
                ShutterRow(c, enabled, record, { settings = true }, { slate = true })
            }
            val modeStrip: @Composable () -> Unit = {
                ModeBar(c) { next ->
                    c.problem = null
                    c.notice = null
                    c.reviewWarning = false
                    c.cameraReady = false
                    c.scanReady = false
                    c.mode = next
                    if (next == Mode.AUDIO && !mic && !micAsked) askMic()
                }
            }
            if (landscape) {
                Row(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f)) { stage() }
                    Column(Modifier.width(294.dp).fillMaxHeight().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.SpaceEvenly) {
                        header(); controls(); actions(); modeStrip()
                    }
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    header()
                    Box(Modifier.weight(1f)) { stage() }
                    controls()
                    actions()
                    modeStrip()
                }
            }
        }
        if (settings) SetupSheet(c, monitor, { monitor = it }, mic, askMic) { settings = false }
        if (slate) SlateSheet(c) { slate = false }
    }
}

@Composable
fun Tool(icon: ImageVector, label: String, enabled: Boolean = true, active: Boolean = false, onClick: () -> Unit) {
    IconButton(onClick, enabled = enabled, modifier = Modifier.size(48.dp)) {
        Box(Modifier.size(38.dp).background(if (active) Ink else Color.Transparent, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, label, tint = if (!enabled) Line else if (active) Base else Ink, modifier = Modifier.size(23.dp))
        }
    }
}

@Composable
fun SmallBadge(label: String, modifier: Modifier = Modifier) {
    Text(label, modifier.background(Color.Black.copy(.78f), RoundedCornerShape(6.dp)).padding(10.dp, 6.dp),
        color = Ink, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun TopBar(c: CaptureController, library: () -> Unit, slate: () -> Unit, settings: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(58.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        Tool(Icons.Outlined.FolderOpen, "Library", !c.busy, onClick = library)
        if (c.recording) Timecode(c.began)
        else Row(Modifier.weight(1f, false).clip(RoundedCornerShape(8.dp)).clickable(enabled = !c.busy, onClick = slate)
            .padding(10.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Movie, "Edit slate", Modifier.size(19.dp), tint = Muted)
            Spacer(Modifier.width(9.dp))
            Text(c.slate.code, fontFamily = Mono, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Tool(Icons.Outlined.Tune, "Capture settings", !c.busy, onClick = settings)
    }
}

@Composable
private fun Timecode(start: Double) {
    var elapsed by remember(start) { mutableDoubleStateOf(0.0) }
    LaunchedEffect(start) { while (true) { elapsed = now() - start; delay(55) } }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).background(Tally, CircleShape))
        Spacer(Modifier.width(9.dp))
        Text(duration(elapsed) + ".%02d".format(Locale.US, (elapsed * 100).toInt() % 100),
            color = Ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 19.sp)
    }
}

fun duration(seconds: Double): String {
    val t = seconds.toInt().coerceAtLeast(0)
    return "%02d:%02d:%02d".format(Locale.US, t / 3600, (t / 60) % 60, t % 60)
}

fun Float.short() = "%.1f".format(Locale.US, this).removeSuffix(".0")
fun videoLabel(height: Int) = if (height == 2160) "4K" else "${height}p"

@Composable
private fun Readouts(c: CaptureController, modifier: Modifier) {
    val s = c.readout
    val opt = c.capabilities
    val format = if (c.mode == Mode.PLATE) "JPEG" else
        "${videoLabel(opt?.video?.height ?: c.settings.height)} ${opt?.fps ?: c.settings.fps}"
    Row(modifier.fillMaxWidth().background(Color.Black.copy(.62f)).padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        listOf(format, s?.iso?.let { "ISO $it" }, s?.exposure?.takeIf { it > 0 }?.let { "1/${(1e9 / it).roundToInt()}" },
            s?.aperture?.let { "ƒ${it.short()}" }, s?.focal?.let { "${it.short()} mm" })
            .filterNotNull().forEach { Text(it, fontFamily = Mono, color = Ink, fontSize = 11.sp, maxLines = 1) }
    }
}

@Composable
private fun TrackingStrip(c: CaptureController, confirmed: Boolean) {
    val front = c.tracking == TakeTracking.FACE
    val camera = if (front) "Front" else "Rear"
    val video = c.arFormat?.let { "${it.height}p  ${it.fps}" } ?: "H.264"
    val label = when {
        !confirmed -> if (front) "Front camera  /  Face mesh" else "Rear camera  /  Scene depth"
        c.problem != null -> "Tracking unavailable"
        c.phase == Phase.SAVING -> "Saving take…"
        !c.scanHasImage -> "Starting preview…"
        c.recording && !c.scanReady -> if (front) "Recording without a face" else "Recording without tracking"
        else -> "$camera  ·  $video  ·  ${if (front) "Face mesh" else "Depth"}"
    }
    Box(Modifier.fillMaxWidth().height(54.dp), contentAlignment = Alignment.Center) {
        Text(label, color = if (c.recording && !c.scanReady) Warn else Muted, fontSize = 13.sp)
    }
}

@Composable
private fun ControlStrip(c: CaptureController, monitor: Monitor, scanConfirmed: Boolean, change: (Monitor) -> Unit) {
    Row(Modifier.fillMaxWidth().height(54.dp).padding(horizontal = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically) {
        when (c.mode) {
            Mode.AUDIO -> SoundRecorder.Kind.entries.forEach { kind ->
                Option(kind.label, c.soundKind == kind, !c.busy) { c.soundKind = kind }
            }
            Mode.SCAN -> {
                val hint = when {
                    !scanConfirmed -> if (c.scanDepth) "Camera path  /  Depth" else "Camera path only"
                    c.problem != null -> "Scan unavailable"
                    c.phase == Phase.SAVING -> "Saving scan…"
                    c.recording && !c.scanReady -> "Waiting for tracking"
                    c.recording && c.scanStatus == "Move slowly for depth" -> "Tracking  ·  No depth maps yet"
                    c.recording -> "Recording camera path"
                    !c.scanHasImage -> "Starting preview…"
                    c.scanReady -> "Ready  ·  Tap record to scan"
                    else -> "Waiting for tracking"
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (scanConfirmed && !c.scanReady && c.problem == null && !c.busy) {
                        CircularProgressIndicator(Modifier.size(14.dp), color = Muted, strokeWidth = 1.5.dp)
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(hint, color = if (c.scanReady) Ink else Muted, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
            }
            else -> {
                Tool(Icons.Outlined.GridOn, "Grid", active = monitor.grid) { change(monitor.copy(grid = !monitor.grid)) }
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    (c.capabilities?.zoom ?: listOf(1f)).forEach { z ->
                        Option(z.short() + "×", z == c.controls.zoom, c.cameraReady && !c.busy) {
                            c.adjust(c.controls.copy(zoom = z))
                        }
                    }
                }
                Tool(Icons.Outlined.BarChart, "Histogram", active = monitor.histogram) {
                    change(monitor.copy(histogram = !monitor.histogram))
                }
            }
        }
    }
}

@Composable
fun Option(text: String, selected: Boolean, enabled: Boolean = true, action: () -> Unit) {
    Box(Modifier.height(48.dp).widthIn(min = 46.dp).clip(RoundedCornerShape(8.dp))
        .semantics { this.selected = selected }.clickable(enabled, role = Role.Button, onClick = action),
        contentAlignment = Alignment.Center) {
        Text(text, color = if (selected) Ink else Muted, fontSize = 13.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            modifier = Modifier.background(if (selected) Line else Color.Transparent, RoundedCornerShape(18.dp)).padding(10.dp, 7.dp))
    }
}

@Composable
private fun ShutterRow(c: CaptureController, enabled: Boolean, press: () -> Unit, settings: () -> Unit, slate: () -> Unit) {
    val plate = c.mode == Mode.PLATE
    val action = if (c.recording) "Stop recording" else when (c.mode) {
        Mode.TAKE -> when (c.tracking) {
            TakeTracking.OFF -> "Record take"
            TakeTracking.DEPTH -> "Record take with depth"
            TakeTracking.FACE -> "Record take with face mesh"
        }
        Mode.SCAN -> "Record scan"
        Mode.PLATE -> "Capture clean plate"
        Mode.AUDIO -> "Record audio"
    }
    Row(Modifier.fillMaxWidth().height(94.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceEvenly) {
        Box(Modifier.width(74.dp), contentAlignment = Alignment.Center) {
            if (c.recording) Text("M ${c.markers}", fontSize = 14.sp, color = Muted, fontFamily = Mono)
            else when (c.mode) {
                Mode.TAKE -> Tool(if (c.settings.mic) Icons.Outlined.Mic else Icons.Outlined.MicOff,
                    if (c.settings.mic) "Mute microphone" else "Enable microphone", !c.busy) {
                    c.settings = c.settings.copy(mic = !c.settings.mic)
                }
                Mode.PLATE -> Tool(Icons.Outlined.FlashlightOn, "Torch", c.capabilities?.flash == true && !c.busy, c.controls.torch) {
                    c.adjust(c.controls.copy(torch = !c.controls.torch))
                }
                else -> Tool(Icons.Outlined.Info, "Mode information", !c.busy, onClick = settings)
            }
        }
        val live = c.recording
        val clickable = (enabled && !c.busy) || live
        Box(Modifier.size(78.dp).clip(CircleShape).border(3.dp, if (clickable) Ink else Line, CircleShape)
            .semantics { contentDescription = action }.clickable(clickable, role = Role.Button, onClick = press),
            contentAlignment = Alignment.Center) {
            Box(Modifier.size(if (live) 32.dp else 64.dp)
                .background(if (!clickable) Line else if (plate) Ink else Tally, if (live) RoundedCornerShape(6.dp) else CircleShape))
        }
        Box(Modifier.width(74.dp), contentAlignment = Alignment.Center) {
            if (live) Tool(Icons.Outlined.Flag, "Add marker") { c.mark() }
            else if (c.trackedTake) Tool(Icons.Outlined.Info, "Mode information", !c.busy, onClick = settings)
            else when (c.mode) {
                Mode.TAKE, Mode.PLATE -> Tool(Icons.Outlined.Cameraswitch, "Flip camera",
                    !c.busy && c.capabilities?.canFlip == true) { c.settings = c.settings.copy(front = !c.settings.front) }
                Mode.AUDIO, Mode.SCAN -> Tool(Icons.Outlined.Movie, "Slate settings", !c.busy, onClick = slate)
            }
        }
    }
}

@Composable
private fun ModeBar(c: CaptureController, select: (Mode) -> Unit) {
    Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Mode.entries.forEach { mode ->
            val selected = mode == c.mode
            Column(Modifier.weight(1f).fillMaxHeight().semantics { this.selected = selected }
                .clickable(!c.busy && !selected, role = Role.Tab) { select(mode) },
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Text(mode.label, color = if (selected) Ink else Muted, fontSize = 14.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
                Spacer(Modifier.height(5.dp))
                Box(Modifier.size(15.dp, 2.dp).background(if (selected) Ink else Color.Transparent))
            }
        }
    }
}
