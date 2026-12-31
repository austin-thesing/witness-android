package dev.witness.android

import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

enum class Mode(val label: String) {
    TAKE("Take"), SCAN("Scan"), PLATE("Plate"), AUDIO("Audio")
}

data class Slate(val scene: String = "01", val shot: String = "A", val take: Int = 1, val notes: String = "") {
    val code get() = "SC$scene-$shot  T$take"
    fun json() = JSONObject().put("scene", scene).put("shot", shot).put("take", take).put("notes", notes)
}

fun now() = SystemClock.elapsedRealtimeNanos() / 1e9
fun File.json(name: String) = resolve(name).let { if (it.isFile) JSONObject(it.readText()) else JSONObject() }
fun File.writeJson(name: String, value: JSONObject) {
    val target = resolve(name)
    target.parentFile!!.mkdirs()
    val temp = resolve("$name.part")
    temp.writeText(value.toString(2) + "\n")
    check(temp.renameTo(target)) { "Could not save $name" }
}

private const val MANIFEST = "manifest.sha256.json"

fun File.bundleFiles() = walkTopDown().filter { it.isFile && it.extension != "part" && it.name != ".DS_Store" }

fun File.writeManifest() {
    val files = JSONArray()
    var total = 0L
    val buffer = ByteArray(256 * 1024)
    bundleFiles().filter { it.name != MANIFEST }.sortedBy { it.path }.forEach { file ->
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        files.put(JSONObject().put("path", file.relativeTo(this).invariantSeparatorsPath)
            .put("bytes", file.length()).put("sha256", digest.digest().joinToString("") { "%02x".format(it) }))
        total += file.length()
    }
    writeJson(MANIFEST, JSONObject().put("schema", 1).put("created_at", Instant.now().toString())
        .put("total_bytes", total).put("files", files))
}

fun File.zipFileName() = "${name.removeSuffix(".witness")}.zip"

fun File.exportZip(output: OutputStream) {
    ZipOutputStream(output.buffered(256 * 1024)).use { zip ->
        bundleFiles().sortedBy { it.path }.forEach { file ->
            zip.setLevel(if (file.extension in setOf("mp4", "jpg", "wav")) 0 else 3)
            zip.putNextEntry(ZipEntry(name + "/" + file.relativeTo(this).invariantSeparatorsPath))
            file.inputStream().use { it.copyTo(zip, 128 * 1024) }
            zip.closeEntry()
        }
    }
}

fun eventLine(time: Double, kind: String, label: String, value: String) =
    listOf(time.toString(), kind, label, value).joinToString(",", postfix = "\n") {
        it.replace(',', ';').replace('\n', ' ').replace('\r', ' ')
    }

class Recording(root: File, val mode: Mode, val slate: Slate, val title: String) {
    val directory: File
    val warnings = mutableListOf<String>()
    val info: JSONObject
    private var started = 0.0

    init {
        val before = now()
        val wall = Instant.now()
        val after = now()
        val host = (before + after) / 2
        val id = UUID.randomUUID().toString()
        val base = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss.SSS"))
        directory = root.resolve("$base.witness")
        check(directory.mkdirs()) { "Could not create recording folder" }
        info = JSONObject().put("format", "witness").put("version", 2).put("schema_minor", 1)
            .put("bundle_id", id).put("app_version", BuildConfig.VERSION_NAME).put("date", wall.toString())
            .put("mode", mode.name.lowercase()).put("title", title).put("notes", slate.notes)
            .put("storage_kind", "internal").put("main", "")
            .put("phone", Build.MODEL).put("system", "Android ${Build.VERSION.RELEASE}")
            .put("is_simulated", Build.FINGERPRINT.contains("emulator") || Build.MODEL.contains("sdk_gphone"))
            .put("slate", slate.json()).put("health", "WARN")
            .put("health_issues", JSONArray(listOf("Recording was interrupted before finalization.")))
        directory.writeJson("info.json", info)
        directory.writeJson("slate/slate.json", slate.json())
        directory.writeJson("clock_sync.json", JSONObject()
            .put("canonical_clock", "android_elapsed_realtime")
            .put("wall_clock_host_start_s", host).put("wall_clock_bracket_s", after - before)
            .put("wall_clock_unix_start_s", wall.toEpochMilli() / 1000.0))
        directory.resolve("events.csv").writeText("t_host,kind,label,value\n")
        journal("begin")
    }

    private fun journal(kind: String) {
        directory.resolve("journal.jsonl").appendText(JSONObject().put("event", kind).put("t_host", now()).toString() + "\n")
    }

    fun begin() {
        started = now()
        journal("part_start")
        event("start", title, time = started)
    }

    fun event(kind: String, label: String, value: String = "", time: Double = now()) {
        directory.resolve("events.csv").appendText(eventLine(time, kind, label, value))
        if (kind == "marker") journal("marker")
    }

    fun finish(end: Double) {
        event("stop", title, time = end)
        journal("part_end")
        journal("finalize_start")
        val take = directory.json("take/info.json")
        val scan = directory.json("scan/info.json")
        val face = directory.json("face/info.json")
        val drops = take.optJSONObject("drops_by_stream") ?: JSONObject()
        if (scan.has("dropped")) drops.put("scan", scan.getInt("dropped"))
        if (face.has("dropped")) drops.put("face_mesh", face.getInt("dropped"))
        val dropped = take.optInt("dropped", 0) + scan.optInt("dropped", 0) + face.optInt("dropped", 0)
        val seconds = if (started > 0) (end - started).coerceAtLeast(0.0) else 0.0
        val parts = listOf("take", "scan", "face", "plates", "audio").filter { directory.resolve(it).isDirectory }
        val movie = listOf("take/back.mp4", "take/face.mp4").firstOrNull { directory.resolve(it).length() > 0 }
        if (movie != null) info.put("main_video", movie)
            .put("main", if ("face" in movie) "phone front" else "phone back")
            .put("take_seconds", take.optDouble("seconds", seconds))
        if (directory.resolve("scan/session.mp4").length() > 0) info.put("arcore_dataset", "scan/session.mp4")
        val concurrent = mode == Mode.TAKE && "scan" in parts
        info.put("seconds", seconds).put("parts", JSONArray(parts))
            .put("scan", if (concurrent) "during" else if ("scan" in parts) "before" else "none")
            .put("scan_shares_space", concurrent)
            .put("has_face_mesh", face.optInt("frames", 0) > 0)
            .put("has_room_depth", scan.optInt("room_depth_frames", 0) > 0)
            .put("has_clean_plate", directory.resolve("plates/clean_plate_01.jpg").exists())
            .put("has_room_tone", directory.resolve("audio/room_tone.wav").exists())
            .put("has_ir", directory.resolve("audio/ir_clap_01.wav").exists())
            .put("dropped", dropped).put("drops_by_stream", drops)
            .put("health", when { dropped > 0 -> "DROPS"; warnings.isNotEmpty() -> "WARN"; else -> "CLEAN" })
            .put("health_issues", JSONArray(warnings.distinct()))
        directory.writeJson("info.json", info)
        journal("committed")
        directory.writeManifest()
    }
}

data class Entry(val dir: File, val meta: JSONObject, val bytes: Long) {
    val title = meta.optString("title", dir.nameWithoutExtension)
    val health = if (dir.resolve(MANIFEST).exists()) meta.optString("health", "WARN") else "INCOMPLETE"
    val movie = dir.resolve(meta.optString("main_video", meta.optString("arcore_dataset"))).takeIf { it.isFile }
    val media = movie ?: dir.bundleFiles().firstOrNull { it.extension == "wav" || it.extension == "jpg" }
    val issue: String? get() = when {
        health == "INCOMPLETE" -> "Recording interrupted"
        health == "CLEAN" -> null
        else -> meta.optJSONArray("health_issues")?.optString(0)?.takeIf { it.isNotBlank() }?.let(::issueLabel)
            ?: if (health == "DROPS") "Dropped frames" else "Check recording details"
    }
}

fun issueLabel(issue: String) = when {
    issue.startsWith("No depth saved.") -> "No depth · Camera timing mismatch"
    issue.startsWith("ARCore returned no depth") -> "No depth · Try more light and movement"
    issue.startsWith("No depth samples") -> "No depth maps saved"
    issue.startsWith("No tracked camera poses") -> "No camera path · Tracking never started"
    issue.startsWith("No face mesh") -> "No mesh · Keep your face in view"
    else -> issue
}

fun readLibrary(root: File) = root.listFiles().orEmpty().filter { it.isDirectory && it.extension == "witness" }
    .sortedByDescending { it.name }.map { dir ->
        val meta = runCatching { dir.json("info.json") }.getOrDefault(JSONObject())
        Entry(dir, meta, dir.bundleFiles().sumOf { it.length() })
    }
