package dev.witness.android.frames

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Size
import dev.witness.android.writeJson
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * Use on one background thread, from the first record request until recorder.stop().
 * MediaRecorder rebases sample timestamps. Match their deltas to the first Camera2
 * result, preserving both clock domains and exposing any unpaired samples.
 */
class FrameLedger(
    private val directory: File,
    characteristics: CameraCharacteristics,
    private val size: Size,
    front: Boolean,
    private val fps: Int,
    private val rotation: Int,
    oneXFocalMm: Float? = null,
) : Closeable {
    private val startNs = SystemClock.elapsedRealtimeNanos()
    private val role = if (front) "face" else "back"
    private val metadata = CameraMetadata(characteristics, size, oneXFocalMm)
    private val realTime = characteristics[CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE] ==
        CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
    private val take = File(directory, "take").apply { mkdirs() }
    private val spool = File(take, "camera.part")
    private val writer = spool.bufferedWriter()
    private var firstError: String? = null
    private var lastSensorNs = 0L
    private var captureCount = 0
    private var minOffsetNs = Long.MAX_VALUE
    private var variableRate = false

    fun capture(result: TotalCaptureResult) {
        if (firstError != null) return
        val callbackNs = SystemClock.elapsedRealtimeNanos()
        val sensorNs = result[CaptureResult.SENSOR_TIMESTAMP] ?: return
        if (sensorNs <= lastSensorNs) return
        try {
            val row = metadata.row(result, sensorNs, callbackNs)
            result[CaptureResult.CONTROL_AE_TARGET_FPS_RANGE]?.let {
                if (it.lower != it.upper) variableRate = true
            }
            writer.appendLine("$sensorNs|${row.legacy}|${row.detail}|${row.optics}")
            lastSensorNs = sensorNs
            captureCount++
            // For UNKNOWN the least-delayed callback is an upper bound on clock shift.
            // Exposure is known latency. The remaining pipeline latency is unknown.
            val exposureNs = result[CaptureResult.SENSOR_EXPOSURE_TIME] ?: 0L
            minOffsetNs = minOf(minOffsetNs, callbackNs - sensorNs - exposureNs)
        } catch (e: Exception) {
            firstError = "Camera metadata stopped after $captureCount frames: ${e.message}"
        }
    }

    fun finish(movie: File): List<String> {
        val extractor = MediaExtractor()
        try {
            writer.close()
            extractor.setDataSource(movie.absolutePath)
            val tracks = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            val video = tracks.indexOfFirst { it.mime.startsWith("video/") }
            check(video >= 0) { "No video track in ${movie.name}" }
            extractor.selectTrack(video)
            val times = sequence {
                while (extractor.sampleTrackIndex >= 0) {
                    yield(extractor.sampleTime)
                    if (!extractor.advance()) break
                }
            }.presentationOrder().iterator()
            check(times.hasNext()) { "Video track has no frames" }
            return spool.useLines { lines ->
                val rows = lines.map {
                    val parts = it.split('|', limit = 4)
                    FrameRow(parts[0].toLong(), parts[1], parts[2], parts[3])
                }
                val matcher = FrameMatcher(rows.iterator(), fps)
                writeTake(movie, tracks[video], tracks.count { it.mime.startsWith("audio/") }, matcher, times)
            }
        } finally {
            extractor.release()
            close()
        }
    }

    override fun close() {
        try {
            writer.close()
        } catch (_: IOException) {
            // finish() already flushes and propagates errors. On abort, discard the spool.
        } finally {
            spool.delete()
        }
    }

    private fun writeTake(
        movie: File,
        format: MediaFormat,
        audioTracks: Int,
        matcher: FrameMatcher,
        times: Iterator<Long>,
    ): List<String> {
        val color = when (format.intOrNull(MediaFormat.KEY_COLOR_STANDARD)) {
            MediaFormat.COLOR_STANDARD_BT709 -> "rec709"
            MediaFormat.COLOR_STANDARD_BT601_NTSC, MediaFormat.COLOR_STANDARD_BT601_PAL -> "rec601"
            MediaFormat.COLOR_STANDARD_BT2020 -> "bt2020"
            else -> ""
        }
        val range = when (format.intOrNull(MediaFormat.KEY_COLOR_RANGE)) {
            MediaFormat.COLOR_RANGE_LIMITED -> "tv"
            MediaFormat.COLOR_RANGE_FULL -> "full"
            else -> ""
        }
        val shiftNs = if (realTime || captureCount == 0) 0L else minOffsetNs
        val (written, missed, drops, firstHost, lastHost, movieUs) =
            FrameTables(take, role, fps, variableRate).write(matcher, times, shiftNs, startNs, color, range)
        val camera = metadata.summary
            .put("type", role).put("api", "Camera2")
            .put("width", size.width).put("height", size.height).put("fps", fps)
            .put("rotation", rotation).put("rotation_in_file", format.intOrNull(MediaFormat.KEY_ROTATION) ?: rotation)
            .put("codec", when (format.mime) {
                MediaFormat.MIMETYPE_VIDEO_AVC -> "H.264"
                MediaFormat.MIMETYPE_VIDEO_HEVC -> "HEVC"
                else -> format.mime
            })
            .put("log", false).put("color_space", color.ifEmpty { null }).put("range", range.ifEmpty { null })
            .put("first_pts_host", firstHost).put("last_pts_host", lastHost)
            .put("written_frames", written).put("expected_slots", written + drops).put("dropped_frames", drops)
            .put("capture_results", captureCount).put("unmatched_samples", missed)
            .put("intrinsics_source", metadata.lens.optString("source", "unavailable"))
            .put("intrinsics_estimated", true)
        val shift = shiftNs / NS_PER_SECOND
        val method = when {
            captureCount == 0 -> "recorder_start_estimate"
            realTime -> "sensor_realtime"
            else -> "minimum_callback_offset_estimate"
        }
        val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION)
            else movieUs
        val info = JSONObject()
            .put("kind", "take").put("main", if (role == "face") "phone front" else "phone back")
            .put("seconds", duration / 1e6).put("fps", fps).put("${role}_frames", written)
            .put("clock_domain", "android_elapsed_realtime").put("sensor_clock_method", method)
            .put("camera_clock_shift", JSONArray(listOf(0.0, 0.0)))
            .put("raw_camera_clock_shift", JSONArray(listOf(shift, shift)))
            .put("sample_matching", "first_sample_relative_pts_nearest_half_frame")
            .put("main_dropped", drops).put("dropped", drops)
            .put("drops_by_stream", JSONObject().put(role, drops))
            .put("drop_summary", JSONObject().put("total", drops).put("main_dropped", drops)
                .put("estimated_from_nominal_fps", !variableRate).put("variable_frame_rate", variableRate))
            .put("cameras", JSONObject().put(role, camera)).put("sound_tracks", audioTracks)
        if (audioTracks > 0) info.put("sound_in", "take/${movie.name}")
        take.writeJson("info.json", info)
        directory.writeJson("lenses.json", JSONObject().put(role, metadata.lens))
        return buildList {
            firstError?.let { add(it) }
            if (!realTime && captureCount > 0) add("Camera clock offset estimated from callbacks")
            if (missed > 0) add("$missed of $written video frames lack camera metadata")
            if (drops > 0) add("$drops estimated missing frames at $fps fps")
        }
    }
}

private val MediaFormat.mime get() = getString(MediaFormat.KEY_MIME).orEmpty()
private fun MediaFormat.intOrNull(key: String) = if (containsKey(key)) getInteger(key) else null
