package dev.witness.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

fun bytes(value: Long) = when {
    value >= 1_000_000_000 -> "%.1f GB".format(Locale.US, value / 1e9)
    value >= 1_000_000 -> "%.1f MB".format(Locale.US, value / 1e6)
    value >= 1000 -> "%.1f KB".format(Locale.US, value / 1e3)
    else -> "$value B"
}

@Composable
fun Library(root: File, selectedDir: File? = null, activeBundle: () -> File? = { null }, close: () -> Unit) {
    var revision by remember { mutableIntStateOf(0) }
    val entries by produceState<List<Entry>?>(null, revision) { value = withContext(Dispatchers.IO) { readLibrary(root) } }
    var current by remember { mutableStateOf<Entry?>(null) }
    LaunchedEffect(entries) {
        if (selectedDir != null && revision == 0) current = entries?.find { it.dir == selectedDir }
    }
    var confirm by remember { mutableStateOf(false) }
    var offload by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.contentResolver
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val selected = current
        if (uri != null && selected != null) {
            progress = true
            scope.launch {
                message = withContext(Dispatchers.IO) {
                    runCatching {
                        selected.dir.exportZip(checkNotNull(resolver.openOutputStream(uri, "w")))
                        "ZIP saved"
                    }.getOrElse { "Export failed. ${it.message.orEmpty()}" }
                }
                progress = false
            }
        }
    }
    val back = { if (!progress) { if (current == null) close() else { current = null; message = null } } }
    BackHandler { back() }
    Column(Modifier.fillMaxSize().background(Base)) {
        Row(Modifier.fillMaxWidth().height(62.dp).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Tool(Icons.AutoMirrored.Outlined.ArrowBack, "Back", !progress, onClick = back)
            Text(current?.title ?: "Library", Modifier.weight(1f).padding(start = 6.dp), fontSize = 21.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Tool(Icons.Outlined.Wifi, "Local transfer", !progress, active = offload) { offload = true }
            if (current != null) Tool(Icons.Outlined.Delete, "Delete recording", !progress) { confirm = true }
        }
        HorizontalDivider(color = Line)
        val item = current
        when {
            item != null -> {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(18.dp)) {
                    item.media?.let { Player(it) }
                    EntryDetails(item)
                }
                message?.let { Text(it, Modifier.padding(horizontal = 18.dp), color = Muted) }
                Button({ export.launch(item.dir.zipFileName()) },
                    Modifier.fillMaxWidth().padding(16.dp).height(50.dp), enabled = !progress) {
                    Icon(Icons.Outlined.FileDownload, null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (progress) "Exporting…" else "Export ZIP  ·  ${bytes(item.bytes)}")
                }
            }
            entries == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            entries.isNullOrEmpty() -> StatusPanel("No recordings yet",
                "Takes, scans, clean plates and audio will appear here.", "Back to camera", close)
            else -> LazyColumn {
                items(entries.orEmpty(), key = { it.dir.name }) { entry ->
                    Row(Modifier.fillMaxWidth().clickable { current = entry }.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Thumbnail(entry)
                        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                            Text(entry.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(entry.dir.nameWithoutExtension.take(19).replace('.', ':'), fontSize = 12.sp, color = Muted)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(bytes(entry.bytes), color = Muted, fontSize = 12.sp)
                            }
                            entry.issue?.let { Text(it, color = Warn, fontSize = 12.sp, lineHeight = 16.sp,
                                maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        }
                        Icon(Icons.Outlined.ChevronRight, null, tint = Muted)
                    }
                    HorizontalDivider(Modifier.padding(start = 100.dp), color = Line)
                }
            }
        }
    }
    if (confirm && current != null) {
        val dir = current!!.dir
        AlertDialog(onDismissRequest = { confirm = false }, title = { Text("Delete this recording?") },
            text = { Text("This removes the local bundle and all of its files. Exported copies are kept.") },
            confirmButton = {
                TextButton({
                    confirm = false
                    scope.launch {
                        progress = true
                        if (withContext(Dispatchers.IO) { dir.deleteRecursively() }) {
                            current = null; message = null; revision++
                        } else message = "Some files could not be deleted."
                        progress = false
                    }
                }) { Text("Delete", color = Tally) }
            }, dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } })
    }
    if (offload) {
        OffloadSheet(root = root, activeBundle = activeBundle, dismiss = { offload = false })
    }
}

@Composable
private fun EntryDetails(entry: Entry) {
    val info = entry.meta
    val summary by produceState<String?>(null, entry.dir) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                when (info.optString("mode")) {
                    "scan" -> {
                        val scan = entry.dir.json("scan/info.json")
                        val poses = scan.getInt("frames")
                        val maps = scan.getInt("room_depth_frames")
                        val reference = if (info.has("arcore_dataset")) "Reference video saved" else "No reference video"
                        "$poses camera poses  ·  $maps depth maps\n$reference"
                    }
                    "take" -> {
                        val take = entry.dir.json("take/info.json")
                        val camera = if (info.optString("main") == "phone front") "face" else "back"
                        val stream = take.getJSONObject("cameras").getJSONObject(camera)
                        val frames = stream.getInt("written_frames")
                        val matched = frames - stream.getInt("unmatched_samples")
                        val tracking = when (info.optString("take_tracking")) {
                            "depth" -> entry.dir.json("scan/info.json").let {
                                "\n${it.optInt("frames", 0)} camera poses  ·  ${it.optInt("room_depth_frames", 0)} depth maps"
                            }
                            "face_mesh" -> entry.dir.json("face/info.json").let {
                                "\n${it.optInt("frames", 0)} face meshes  ·  ${it.optInt("missing", 0)} missing"
                            }
                            else -> ""
                        }
                        "${stream.getInt("width")} × ${stream.getInt("height")}  ·  ${stream.getInt("fps")} fps  ·  ${stream.getString("codec")}\nCamera data on $matched of $frames frames$tracking"
                    }
                    else -> null
                }
            }.getOrNull()
        }
    }
    val files by produceState(emptyList<Pair<String, Long>>(), entry.dir) {
        value = withContext(Dispatchers.IO) {
            entry.dir.bundleFiles().map { it.relativeTo(entry.dir).path to it.length() }.sortedBy { it.first }.toList()
        }
    }
    Spacer(Modifier.height(18.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(duration(info.optDouble("take_seconds", info.optDouble("seconds", 0.0))), fontFamily = Mono)
        Text(entry.health, fontFamily = Mono, color = if (entry.health == "CLEAN") Ink else Warn)
    }
    summary?.let { Text(it, Modifier.padding(vertical = 10.dp), color = Muted, fontSize = 14.sp, lineHeight = 20.sp) }
    info.optJSONArray("health_issues")?.let { issues ->
        repeat(issues.length()) { Text(issues.optString(it), color = Warn, fontSize = 13.sp) }
    }
    if (info.optString("notes").isNotEmpty()) Text(info.optString("notes"), Modifier.padding(top = 12.dp))
    Text("Bundle files", Modifier.padding(top = 24.dp, bottom = 10.dp), fontSize = 18.sp, fontWeight = FontWeight.Medium)
    files.forEach { (name, count) ->
        HorizontalDivider(color = Line)
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f), fontFamily = Mono, fontSize = 12.sp)
            Spacer(Modifier.width(8.dp))
            Text(bytes(count), color = Muted, fontSize = 12.sp)
        }
    }
}

private fun loadImage(file: File, thumb: Boolean): Bitmap? = runCatching {
    if (file.extension == "jpg") {
        val options = BitmapFactory.Options().apply { inSampleSize = if (thumb) 16 else 2 }
        val image = BitmapFactory.decodeFile(file.path, options) ?: return null
        val degrees = androidx.exifinterface.media.ExifInterface(file).rotationDegrees
        if (degrees == 0) image else Bitmap.createBitmap(image, 0, 0, image.width, image.height,
            android.graphics.Matrix().apply { postRotate(degrees.toFloat()) }, true)
    } else if (file.extension == "mp4") {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(file.path)
            if (android.os.Build.VERSION.SDK_INT >= 27)
                reader.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 240, 240)
            else reader.frameAtTime
        } finally { reader.release() }
    } else null
}.getOrNull()

@Composable
private fun Thumbnail(entry: Entry) {
    val bitmap by produceState<Bitmap?>(null, entry.dir) {
        value = withContext(Dispatchers.IO) { entry.media?.let { loadImage(it, true) } }
    }
    Box(Modifier.size(68.dp).clip(RoundedCornerShape(8.dp)).background(Line), contentAlignment = Alignment.Center) {
        bitmap?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: Icon(when (entry.meta.optString("mode")) {
                "scan" -> Icons.Outlined.ViewInAr
                "audio" -> Icons.Outlined.GraphicEq
                else -> Icons.Outlined.Movie
            }, null, tint = Ink)
    }
}

@Composable
private fun Player(file: File) {
    val context = LocalContext.current
    var failure by remember { mutableStateOf(false) }
    when (file.extension) {
        "mp4" -> {
            val player = remember(file) { VideoView(context) }
            AndroidView(factory = {
                player.apply {
                    setMediaController(MediaController(context).apply { setAnchorView(player) })
                    setOnPreparedListener { seekTo(1) }
                    setOnErrorListener { _, _, _ -> failure = true; true }
                    setVideoURI(Uri.fromFile(file))
                }
            }, modifier = Modifier.fillMaxWidth().height(245.dp))
            DisposableEffect(player) { onDispose { player.stopPlayback() } }
        }
        "jpg" -> {
            val bitmap by produceState<Bitmap?>(null, file) { value = withContext(Dispatchers.IO) { loadImage(file, false) } }
            bitmap?.let { Image(it.asImageBitmap(), "Clean plate", Modifier.fillMaxWidth().heightIn(max = 420.dp)) }
        }
        "wav" -> {
            var playing by remember { mutableStateOf(false) }
            val player = remember(file) { MediaPlayer() }
            DisposableEffect(player) {
                player.setOnCompletionListener { playing = false; it.seekTo(0) }
                player.setOnErrorListener { _, _, _ -> failure = true; true }
                runCatching { player.setDataSource(file.path); player.prepare() }.onFailure { failure = true }
                onDispose { player.release() }
            }
            OutlinedButton({
                if (playing) player.pause() else player.start()
                playing = !playing
            }, enabled = !failure) {
                Icon(if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, null)
                Text(if (playing) "Pause audio" else "Play audio")
            }
        }
    }
    if (failure) Text("Playback unavailable. Export the original file for inspection.", color = Warn)
}
