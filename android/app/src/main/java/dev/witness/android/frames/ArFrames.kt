package dev.witness.android.frames

import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import com.google.ar.core.Frame
import com.google.ar.core.ImageMetadata
import com.google.ar.core.exceptions.MetadataNotFoundException
import com.google.ar.core.exceptions.NotYetAvailableException
import dev.witness.android.writeJson
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import kotlin.math.abs

/** Small value snapshot. No native frame or camera image survives a session update. */
internal data class ArSample(
    val hostNs: Long, val cameraNs: Long?, val callbackNs: Long,
    val lens: Intrinsics, val exposureNs: Long? = null, val iso: Int? = null,
    val aperture: Double? = null, val focalMm: Double? = null,
) {
    val exposure get() = exposureNs?.div(NS_PER_SECOND)

    fun spoolLine(): String {
        val legacy = csv(exposure, iso, null, lens.fx, lens.fy, lens.cx, lens.cy, iso, null, null, null)
        val detail = csv(
            callbackNs / NS_PER_SECOND, exposure, iso, aperture, null, null, null, null, null, null,
            null, null, null, lens.fx, lens.fy, lens.cx, lens.cy, null, null, null, null, null, null, null, null,
        )
        return "$hostNs|${cameraNs ?: ""}|$legacy|$detail|${csv(null, focalMm, null)}"
    }
}

private inline fun <T> ImageMetadata?.field(read: ImageMetadata.() -> T): T? =
    try { this?.read() } catch (_: MetadataNotFoundException) { null }

private fun Float?.positive() = this?.takeIf { it.isFinite() && it > 0 }?.toDouble()

/**
 * AR video is the full, unmirrored GPU texture in sensor orientation. The host
 * time used for EGL presentation is also the key in scan/path.csv and face data.
 * Read MP4 PTS separately, so file timescale rounding never changes that key.
 */
internal class ArFrames(
    private val root: File, front: Boolean, private val width: Int, private val height: Int,
    private val fps: Int, private val rotation: Int, private val mic: Boolean,
) : AutoCloseable {
    private val role = if (front) "face" else "back"
    private val take = root.resolve("take").apply { mkdirs() }
    private val spool = take.resolve("ar_camera.part")
    private val out = spool.bufferedWriter()
    private var first: ArSample? = null
    private var count = 0
    private var writeError: String? = null
    private var estimated = false

    fun add(frame: Frame, timeNs: Long) {
        if (writeError != null) return
        val arrival = SystemClock.elapsedRealtimeNanos()
        val k = frame.camera.textureIntrinsics
        val size = k.imageDimensions
        val sx = width.toDouble() / size[0]
        val sy = height.toDouble() / size[1]
        val focal = k.focalLength
        val center = k.principalPoint
        val metadata = try { frame.imageMetadata } catch (_: NotYetAvailableException) { null }
        add(ArSample(
            timeNs, frame.androidCameraTimestamp.takeIf { it > 0 }, arrival,
            Intrinsics(focal[0] * sx, focal[1] * sy, center[0] * sx, center[1] * sy),
            metadata.field { getLong(ImageMetadata.SENSOR_EXPOSURE_TIME) }?.takeIf { it > 0 },
            metadata.field { getInt(ImageMetadata.SENSOR_SENSITIVITY) }?.takeIf { it > 0 },
            metadata.field { getFloat(ImageMetadata.LENS_APERTURE) }.positive(),
            metadata.field { getFloat(ImageMetadata.LENS_FOCAL_LENGTH) }.positive(),
        ))
    }

    internal fun add(sample: ArSample) {
        if (first == null) first = sample
        if (sample.hostNs != sample.cameraNs) estimated = true
        try {
            out.appendLine(sample.spoolLine())
            count++
        } catch (e: IOException) {
            writeError = "AR frame metadata stopped after $count frames: ${e.message}"
        }
    }

    override fun close() {
        try { out.close() } finally { spool.delete() }
    }

    fun finish(frameTimesNs: List<Long>): List<String> = use {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(take.resolve("$role.mp4").absolutePath)
            val tracks = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            fun MediaFormat.isType(type: String) = getString(MediaFormat.KEY_MIME)?.startsWith(type) == true
            val video = tracks.indexOfFirst { it.isType("video/") }
            check(video >= 0) { "AR take has no video track" }
            extractor.selectTrack(video)
            val pts = sequence {
                while (extractor.sampleTrackIndex >= 0) {
                    yield(extractor.sampleTime)
                    if (!extractor.advance()) break
                }
            }.presentationOrder()
            val format = tracks[video]
            val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else null
            writeTables(frameTimesNs, pts, tracks.count { it.isType("audio/") }, duration)
        } finally {
            extractor.release()
        }
    }

    internal fun writeTables(
        frameTimesNs: List<Long>, ptsUs: Sequence<Long>, audioTracks: Int, durationUs: Long? = null,
    ): List<String> {
        out.close()
        check(frameTimesNs.isNotEmpty()) { "AR encoder returned no video frames" }
        // The muxer rebases video to the first encoded sample. Verify each
        // interval before pairing by index, allowing MP4 timescale quantization.
        var startUs: Long? = null
        var previousUs = Long.MIN_VALUE
        val movie = ptsUs.mapIndexed { index, us ->
            if (startUs == null) startUs = us
            val ns = frameTimesNs.getOrNull(index) ?: error("More MP4 samples than AR encoder times")
            check(us > previousUs && abs(ns - frameTimesNs.first() - (us - startUs) * 1000L) <= 1_000_000L) {
                "AR video timestamps disagree at frame $index"
            }
            previousUs = us
            us
        }.iterator()
        check(movie.hasNext()) { "AR video track is empty" }
        val stats = spool.useLines { lines ->
            val rows = lines.map { line ->
                val p = line.split('|', limit = 5)
                FrameRow(p[0].toLong(), p[2], p[3], p[4], p[1].toLongOrNull())
            }
            // EGL ns are rounded to µs by the codec. Match only within that
            // precision, and report actual skipped inputs regardless of AE rate.
            val matcher = FrameMatcher(rows.iterator(), fps, toleranceNs = 1_000L)
            FrameTables(take, role, fps, variableRate = true).write(
                matcher, movie, 0, frameTimesNs.first(), "", "", frameTimesNs.iterator(),
            )
        }
        val source = first
        val lens = JSONObject().put("reference", JSONArray(listOf(width, height)))
            .put("source", if (source == null) "unavailable" else "arcore_texture_intrinsics")
            .put("estimated", true).put("fx", source?.lens?.fx).put("fy", source?.lens?.fy)
            .put("cx", source?.lens?.cx).put("cy", source?.lens?.cy)
        val camera = JSONObject().put("type", role).put("api", "ARCore")
            .put("width", width).put("height", height).put("fps", fps)
            .put("rotation", rotation).put("rotation_in_file", rotation).put("mirrored", false)
            .put("codec", "H.264").put("log", false)
            .put("summary_host_s", source?.hostNs?.div(NS_PER_SECOND))
            .put("exposure", source?.exposure).put("iso", source?.iso)
            .put("fstop", source?.aperture).put("focal_length_mm", source?.focalMm)
            .put("first_pts_host", stats.firstHost).put("last_pts_host", stats.lastHost)
            .put("written_frames", stats.written).put("expected_slots", stats.written + stats.drops)
            .put("dropped_frames", stats.drops).put("capture_results", count)
            .put("unmatched_samples", stats.missed).put("intrinsics_source", lens.getString("source"))
            .put("intrinsics_estimated", true)
        val info = JSONObject().put("kind", "take").put("main", if (role == "face") "phone front" else "phone back")
            .put("seconds", (durationUs ?: stats.durationUs) / 1e6).put("fps", fps).put("${role}_frames", stats.written)
            .put("clock_domain", "android_elapsed_realtime")
            .put("sensor_clock_method", if (estimated) "arcore_frame_to_host_estimate" else "sensor_realtime")
            .put("sample_matching", "egl_presentation_host_ns_within_1us")
            .put("camera_clock_shift", JSONArray(listOf(0.0, 0.0)))
            .put("main_dropped", stats.drops).put("dropped", stats.drops)
            .put("drops_by_stream", JSONObject().put(role, stats.drops))
            .put("drop_summary", JSONObject().put("total", stats.drops).put("main_dropped", stats.drops)
                .put("estimated_from_nominal_fps", false).put("variable_frame_rate", true))
            .put("cameras", JSONObject().put(role, camera)).put("sound_tracks", audioTracks)
        if (audioTracks > 0) info.put("sound_in", "take/$role.mp4")
        take.writeJson("info.json", info)
        root.writeJson("lenses.json", JSONObject().put(role, lens))
        return buildList {
            writeError?.let { add(it) }
            if (mic && audioTracks == 0) add("AR take has no microphone track")
            if (estimated) add("AR camera clock estimated from frame arrival")
            if (stats.missed > 0) add("${stats.missed} of ${stats.written} video frames lack AR camera metadata")
            if (stats.drops > 0) add("${stats.drops} submitted AR frames missing from video")
        }
    }
}
