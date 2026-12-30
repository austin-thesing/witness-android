package dev.witness.android.sound

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** The caller serializes start/stop and grants RECORD_AUDIO before starting. */
class SoundRecorder {
    enum class Kind(val stem: String, val role: String) {
        ROOM_TONE("room_tone", "room_tone"),
        WILD("wild_01_wild", "wild"),
        CLAP("ir_clap_01", "ir")
    }

    @Volatile var peak = 0f
        private set
    @Volatile private var stopping = false
    private var worker: Thread? = null
    private val issues = mutableListOf<String>()

    @SuppressLint("MissingPermission")
    fun start(directory: File, kind: Kind, onError: (String) -> Unit) {
        check(worker == null) { "Audio is already recording" }
        val audio = File(directory, "audio")
        check(audio.mkdirs() || audio.isDirectory) { "Cannot create audio folder" }
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val mono = AudioFormat.CHANNEL_IN_MONO
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, mono, encoding)
        check(minimum > 0) { "48 kHz mono recording is unavailable" }
        val input = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.UNPROCESSED)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                .setEncoding(encoding).setChannelMask(mono).build())
            .setBufferSizeInBytes(maxOf(minimum, SAMPLE_RATE / 2))
            .build()
        try {
            input.startRecording()
            check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone is busy" }
            val destination = File(audio, "${kind.stem}.wav")
            val wav = PcmWave(destination)
            stopping = false
            issues.clear()
            val thread = Thread({
                val levels = AudioLevels()
                val clock = CaptureClock()
                val route = runCatching { input.routedDevice }.getOrNull()
                var failure: String? = null
                try {
                    wav.use { record(input, it, levels, clock) }
                    check(levels.frames > 0) { "No audio samples received" }
                } catch (e: Exception) {
                    failure = e.message ?: "Microphone recording failed"
                    issues += failure
                } finally {
                    peak = 0f
                    runCatching { input.stop() }
                    input.release()
                }
                if (levels.frames > 0 && destination.isFile) {
                    if (levels.peakDb == -96.0) issues += "Microphone returned silence"
                    if (levels.clipped > 0) issues += "Audio clipped (${levels.clipped} samples)"
                    try {
                        writeMetadata(audio, kind, levels, clock, route)
                    } catch (e: Exception) {
                        issues += "Could not save audio metadata: ${e.message}"
                    }
                }
                if (!stopping && failure != null) onError(failure)
            }, "Witness audio")
            worker = thread
            try {
                thread.start()
            } catch (e: Exception) {
                worker = null
                wav.close()
                throw e
            }
        } catch (e: Exception) {
            input.release()
            throw e
        }
    }

    fun stop(): List<String> {
        val thread = worker ?: return emptyList()
        stopping = true
        if (thread !== Thread.currentThread()) thread.join()
        worker = null
        return issues.toList()
    }

    private class CaptureClock {
        var start = 0.0
        var hardware = false
        private val stamp = AudioTimestamp()

        fun observe(input: AudioRecord, now: Long, frames: Long) {
            if (hardware) return
            if (start == 0.0) start = now / 1e9 - frames.toDouble() / SAMPLE_RATE
            // Use the same clock as SensorEvent.timestamp, not uptime or Unix time.
            val result = runCatching {
                input.getTimestamp(stamp, AudioTimestamp.TIMEBASE_BOOTTIME)
            }.getOrNull()
            if (result == AudioRecord.SUCCESS && stamp.framePosition > 0 && stamp.nanoTime > 0) {
                val measured = stamp.nanoTime / 1e9 - stamp.framePosition.toDouble() / SAMPLE_RATE
                if (kotlin.math.abs(measured - start) < 1) {
                    start = measured
                    hardware = true
                }
            }
        }
    }

    private fun record(input: AudioRecord, wav: PcmWave, levels: AudioLevels, clock: CaptureClock) {
        val buffer = ShortArray(CHUNK_SAMPLES)
        var lastRead = SystemClock.elapsedRealtimeNanos()
        while (!stopping) {
            // Keep stop() independent of a stalled or disconnected input.
            val count = input.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
            val now = SystemClock.elapsedRealtimeNanos()
            check(count >= 0) { "Microphone read failed ($count)" }
            if (count == 0) {
                check(now - lastRead < 3_000_000_000L) { "Microphone stopped supplying samples" }
                Thread.sleep(8)
                continue
            }
            lastRead = now
            clock.observe(input, now, levels.frames + count)
            wav.write(buffer, count)
            peak = maxOf(levels.ingest(buffer, count), peak * .93f)
        }
    }

    private fun writeMetadata(
        audio: File, kind: Kind, levels: AudioLevels, clock: CaptureClock, route: AudioDeviceInfo?
    ) = with(levels) {
        val file = "${kind.stem}.wav"
        val channel = JSONObject().put("role", kind.role).put("file", file)
            .put("peak_dbfs", peakDb).put("rms_dbfs", rmsDb).put("clipped_samples", clipped)
            .put("lufs_i", integratedLufs).put("frames", frames).put("start_t_host", clock.start)
        val info = JSONObject().put("strategy", "android_mono").put("distinctness", "single")
            .put("sample_rate", SAMPLE_RATE).put("bit_depth", 16).put("sync_events", JSONArray())
            .put("channels", JSONArray().put(channel))
            .put("clock_domain", "elapsed_realtime")
            .put("timestamp_source", if (clock.hardware) "audio_timestamp" else "first_read_estimate")
        if (route != null) {
            info.put("hardware_route", JSONObject()
                .put("input_name", route.productName.toString())
                .put("port_type", "android_${route.type}")
                .put("is_external", route.type != AudioDeviceInfo.TYPE_BUILTIN_MIC))
        }
        File(audio, "info.json").writeText(info.toString(2))

        // These companion files are decoded by the Swift Codable snapshot types.
        val snapshot = JSONObject().put("peakDBFS", peakDb)
        if (kind == Kind.WILD) {
            snapshot.put("id", UUID.randomUUID().toString()).put("filename", file)
                .put("tag", "Wild").put("note", "").put("durationSeconds", duration)
                .put("startTHost", clock.start).put("rmsDBFS", rmsDb).put("lufsI", integratedLufs)
            File(audio, "wild_tracks.json").writeText(JSONArray().put(snapshot).toString(2))
        } else {
            snapshot.put("phase", "done").put("elapsedSeconds", duration)
                .put("noiseFloorDBFS", noiseFloorDb).put("savedPath", "audio/$file")
            if (kind == Kind.ROOM_TONE) {
                val events = JSONArray()
                for (spike in spikes) {
                    events.put(JSONObject().put("id", UUID.randomUUID().toString())
                        .put("atSeconds", spike.seconds).put("peakDBFS", spike.peakDb)
                        .put("deltaAboveFloorDB", spike.deltaDb))
                }
                snapshot.put("countdownRemaining", 0).put("targetSeconds", duration)
                    .put("currentRMSDBFS", history.lastOrNull() ?: rmsDb).put("lufsM", momentaryLufs)
                    .put("lowBandDB", lowDb).put("midBandDB", midDb).put("highBandDB", highDb)
                    .put("spikes", events).put("historyDB", JSONArray(history))
            } else {
                snapshot.put("method", "clap").put("snrDB", peakDb - noiseFloorDb)
                    .put("qualityNote", "Raw clap recording. No RT60 analysis.")
                    .put("octaveRT60", JSONObject()).put("decayCurveDB", JSONArray()).put("decayDurationS", 0)
                if (peakDb > -96) snapshot.put("impulseTHost", clock.start + peakFrame.toDouble() / SAMPLE_RATE)
            }
            File(audio, "${kind.stem}.json").writeText(snapshot.toString(2))
        }
    }
}
