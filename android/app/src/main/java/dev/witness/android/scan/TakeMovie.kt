package dev.witness.android.scan

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.SystemClock
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * The EGL producer sets the host capture timestamp on each submitted buffer.
 * Keep those timestamps from the encoded samples, including any gaps. Audio
 * and video must share an origin even when the microphone starts first.
 */
internal class TakeMovie(file: File, width: Int, height: Int, fps: Int, rotation: Int, mic: Boolean) {
    private val video = MovieTrack(MediaFormat.MIMETYPE_VIDEO_AVC)
    private var audio: MovieMic? = null
    private var muxer: MediaMuxer? = null
    private var started = false
    private val timeline = MovieTimeline()
    private val times = mutableListOf<Long>()
    private val warnings = mutableListOf<String>()
    private val pending = mutableListOf<Pending>()
    private var pendingBytes = 0
    private val worker = Thread(::encode, "Witness movie")
    @Volatile private var stopping = false
    @Volatile var failure: Exception? = null
        private set

    private var encoderSurface: Surface? = null
    val surface: Surface get() = checkNotNull(encoderSurface)
    val peak get() = audio?.peak ?: 0f
    /** Available after finish(). Codec timestamps are quantized to microseconds. */
    val frameTimesNs: List<Long> get() = times

    init {
        try {
            file.parentFile?.mkdirs()
            muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer!!.setOrientationHint(rotation)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, (width * height * fps / 3).coerceIn(3_000_000, 50_000_000))
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (android.os.Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            video.codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoderSurface = video.codec.createInputSurface()
            video.codec.start()
            if (mic) audio = MovieMic()
            worker.start()
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    /** Called off the GL thread, after its last swap and encoder window teardown. */
    fun finish(): List<String> {
        stopping = true
        worker.join()
        return warnings.toList()
    }

    private fun encode() {
        try {
            val sound = audio
            var deadline = Long.MAX_VALUE
            while (!video.ended || sound?.track?.ended == false) {
                if (stopping && deadline == Long.MAX_VALUE) {
                    deadline = SystemClock.elapsedRealtime() + 5000
                    video.codec.signalEndOfInputStream()
                }
                check(SystemClock.elapsedRealtime() < deadline) { "Timed out draining movie" }
                sound?.feed(stopping)
                video.drain(if (sound == null) 10_000 else 4_000, ::accept)
                sound?.track?.drain(if (video.ended) 4_000 else 0, ::accept)
            }
        } catch (e: Exception) {
            failure = e
            warnings += "Movie capture interrupted: ${e.message}"
        } finally {
            try {
                if (!started && timeline.videoStartUs != null) startMuxer(withAudio = false)
                if (started) muxer!!.stop()
            } catch (e: Exception) {
                warnings += "Could not finalize movie: ${e.message}"
            }
            if (times.isEmpty()) warnings += "No video samples recorded"
            if (audio?.estimated == true) warnings += "Microphone clock estimated from first read"
            release()
        }
    }

    // A codec can emit samples before the other codec has supplied a track format.
    // Copy only this bounded preroll. Steady state writes directly from codec buffers.
    private class Pending(val track: MovieTrack, val data: ByteBuffer, val info: MediaCodec.BufferInfo)
    private fun accept(track: MovieTrack, data: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (!started) {
            timeline.observe(track === video, info.presentationTimeUs)
            if (timeline.videoStartUs != null && (audio == null || timeline.audioReady)) {
                startMuxer(timeline.audioReady)
            } else {
                pendingBytes += info.size
                check(pendingBytes <= 16 * 1024 * 1024 && pending.size < 512) { "Movie startup stalled" }
                val bytes = ByteBuffer.allocateDirect(info.size)
                bytes.put(data).flip()
                val copy = MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) }
                pending += Pending(track, bytes, copy)
                return
            }
        }
        write(track, data, info)
    }

    private fun startMuxer(withAudio: Boolean) {
        val mux = checkNotNull(muxer)
        video.index = mux.addTrack(video.codec.outputFormat)
        if (withAudio) {
            val track = checkNotNull(audio).track
            track.index = mux.addTrack(track.codec.outputFormat)
        } else if (audio != null) {
            warnings += "No synchronized microphone audio recorded"
        }
        mux.start()
        started = true
        for (sample in pending) write(sample.track, sample.data, sample.info)
        pending.clear()
    }

    private fun write(track: MovieTrack, data: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (track.index < 0) return
        val hostUs = info.presentationTimeUs
        info.presentationTimeUs = timeline.relativeUs(hostUs) ?: return
        muxer!!.writeSampleData(track.index, data, info)
        if (track === video) times += hostUs * 1000L
    }

    private fun release() {
        runCatching { audio?.release() }
        runCatching { video.codec.release() }
        runCatching { encoderSurface?.release() }
        runCatching { muxer?.release() }
    }
}

internal class MovieTimeline {
    var videoStartUs: Long? = null
        private set
    private var lastAudioUs = Long.MIN_VALUE
    val audioReady get() = videoStartUs?.let { lastAudioUs >= it } ?: false

    fun observe(video: Boolean, hostUs: Long) {
        if (!video) lastAudioUs = hostUs
        else if (videoStartUs == null) videoStartUs = hostUs
    }

    fun relativeUs(hostUs: Long): Long? = videoStartUs?.let { (hostUs - it).takeIf { t -> t >= 0 } }
}

private class MovieTrack(mime: String) {
    val codec: MediaCodec = MediaCodec.createEncoderByType(mime)
    var index = -1
    var ended = false
    private val info = MediaCodec.BufferInfo()

    fun drain(timeoutUs: Long, accept: (MovieTrack, ByteBuffer, MediaCodec.BufferInfo) -> Unit) {
        if (ended) return
        var wait = timeoutUs
        while (true) {
            val id = codec.dequeueOutputBuffer(info, wait)
            wait = 0
            if (id == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (id < 0) continue // MediaMuxer reads the output format when both tracks are ready.
            try {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    accept(this, checkNotNull(codec.getOutputBuffer(id)), info)
                }
            } finally {
                codec.releaseOutputBuffer(id, false)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                ended = true
                return
            }
        }
    }
}

private const val RATE = 48_000

/** A non-blocking pump keeps camera draining independent of microphone reads. */
@SuppressLint("MissingPermission")
private class MovieMic {
    val track = MovieTrack(MediaFormat.MIMETYPE_AUDIO_AAC)
    private var input: AudioRecord? = null
    private val pcm = ShortArray(1024)
    private var used = 0
    private var frames = 0L
    private var startNs = 0L
    private var lastReadMs = SystemClock.elapsedRealtime()
    private var ended = false
    var estimated = false
        private set
    @Volatile var peak = 0f
        private set

    init {
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            }
            track.codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            track.codec.start()
            val mask = AudioFormat.CHANNEL_IN_MONO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val min = AudioRecord.getMinBufferSize(RATE, mask, encoding)
            check(min > 0) { "48 kHz microphone unavailable" }
            val recorder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                    .setChannelMask(mask).setEncoding(encoding).build())
                .setBufferSizeInBytes(maxOf(min, RATE / 2))
                .build()
            input = recorder
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone is busy" }
            lastReadMs = SystemClock.elapsedRealtime()
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    fun feed(stopping: Boolean) {
        if (ended) return
        val recorder = checkNotNull(input)
        if (!stopping && used < pcm.size) {
            val n = recorder.read(pcm, used, pcm.size - used, AudioRecord.READ_NON_BLOCKING)
            check(n >= 0) { "Microphone read failed ($n)" }
            if (n > 0) {
                lastReadMs = SystemClock.elapsedRealtime()
                used += n
            }
            check(SystemClock.elapsedRealtime() - lastReadMs < 3000) { "Microphone stopped" }
            if (used < pcm.size) return
        }
        val codec = track.codec
        val id = codec.dequeueInputBuffer(0)
        if (id < 0) return
        if (frames == 0L) {
            val estimatedNs = SystemClock.elapsedRealtimeNanos() - used * 1_000_000_000L / RATE
            val stamp = AudioTimestamp()
            val ok = recorder.getTimestamp(stamp, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS
            val measuredNs = stamp.nanoTime - stamp.framePosition * 1_000_000_000L / RATE
            estimated = !ok || stamp.framePosition <= 0 || abs(estimatedNs - measuredNs) > 1_000_000_000L
            startNs = if (estimated) estimatedNs else measuredNs
        }
        val ptsUs = startNs / 1000 + frames * 1_000_000L / RATE
        if (used == 0) {
            codec.queueInputBuffer(id, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            ended = true
            return
        }
        val bytes = checkNotNull(codec.getInputBuffer(id))
        bytes.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm, 0, used)
        var high = 0
        for (i in 0 until used) high = maxOf(high, abs(pcm[i].toInt()))
        peak = maxOf(peak * .90f, high / 32768f)
        codec.queueInputBuffer(id, 0, used * 2, ptsUs, 0)
        frames += used
        used = 0
    }

    fun release() {
        runCatching { input?.stop() }
        runCatching { input?.release() }
        track.codec.release()
    }
}
