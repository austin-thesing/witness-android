@file:Suppress("DEPRECATION")

package dev.witness.android

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.CameraCharacteristics as CC
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.util.Range
import android.util.Size
import android.view.Surface
import dev.witness.android.frames.FrameLedger
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

data class VideoSettings(
    val front: Boolean = false, val height: Int = 1080, val fps: Int = 30,
    val hevc: Boolean = false, val mic: Boolean = true,
)
data class CameraOptions(
    val preview: Size, val video: Size, val sizes: List<Size>, val fps: Int, val rates: List<Int>,
    val sensorOrientation: Int, val zoom: List<Float>, val canFlip: Boolean,
    val ev: IntRange, val step: Float, val canLock: Boolean, val flash: Boolean,
    val maxDiopters: Float, val calibratedFocus: Boolean,
)
data class Controls(
    val zoom: Float = 1f, val ev: Int = 0, val locked: Boolean = false, val torch: Boolean = false,
    val focus: Float? = null,
)
data class Readout(val iso: Int?, val exposure: Long?, val focal: Float?, val aperture: Float?)

/** All mutations and Camera2 callbacks run on the same HandlerThread. */
class CameraEngine(
    private val context: Context,
    private val handler: Handler,
    private val report: (CameraOptions) -> Unit,
    private val meter: (Readout) -> Unit,
    private val fail: (String) -> Unit,
) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var preview: Surface? = null
    private var jpeg: ImageReader? = null
    private var recorder: MediaRecorder? = null
    private var ledger: FrameLedger? = null
    private var output: File? = null
    private lateinit var chars: CC
    private lateinit var options: CameraOptions
    private lateinit var config: VideoSettings
    private lateinit var fpsRange: Range<Int>
    private var controls = Controls()
    private var generation = 0
    private var sequence = 0
    private var recording = false
    private var repeatingId = -1
    private val afterDrain = ArrayDeque<() -> Unit>()
    private val drainTimeout = Runnable { completeDrain() }
    private var oneXFocal: Float? = null
    private var lastMeter = 0.0
    private var ready: (() -> Unit)? = null

    @SuppressLint("MissingPermission")
    fun open(texture: SurfaceTexture, settings: VideoSettings, plate: Boolean, onReady: () -> Unit) {
        close()
        val token = generation
        config = settings
        val cameras = manager.cameraIdList.associateWith { manager.getCameraCharacteristics(it) }
        val facing = if (settings.front) CC.LENS_FACING_FRONT else CC.LENS_FACING_BACK
        val camera = cameras.entries.firstOrNull { it.value[CC.LENS_FACING] == facing }
            ?: error("No ${if (settings.front) "front" else "rear"} camera found.")
        chars = camera.value
        val streams = checkNotNull(chars[CC.SCALER_STREAM_CONFIGURATION_MAP])
        val videoSizes = streams.getOutputSizes(MediaRecorder::class.java)
            .filter { it.width <= 3840 && it.height <= 2160 }
        val sizes = videoSizes.filter { it.height in setOf(720, 1080, 2160) && it.width * 9 == it.height * 16 }
            .ifEmpty { listOf(videoSizes.maxBy { it.width }) }.sortedBy { it.height }
        val video = sizes.minBy { abs(it.height - config.height) }
        val views = streams.getOutputSizes(SurfaceTexture::class.java)
        val jpg = if (plate) streams.getOutputSizes(ImageFormat.JPEG).filter { it.width.toLong() * it.height <= 16_000_000 }
            .maxByOrNull { it.width * it.height } ?: streams.getOutputSizes(ImageFormat.JPEG).minBy { it.width } else null
        val ratio = (jpg ?: video).let { it.width.toFloat() / it.height }
        val view = views.filter { it.width <= 1920 && it.height <= 1080 }.ifEmpty { views.toList() }
            .minBy { abs(it.width.toFloat() / it.height - ratio) * 10000 + abs(it.width - 1280) / 100f }
        val ranges = chars[CC.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES].orEmpty()
        val minDuration = streams.getOutputMinFrameDuration(MediaRecorder::class.java, video)
        val rates = listOf(24, 25, 30, 60).filter { rate ->
            ranges.any { it.upper == rate } && minDuration * rate <= 1_010_000_000L
        }.ifEmpty { listOf(ranges.minByOrNull { abs(it.upper - 30) }?.upper ?: 30) }
        val rate = rates.minBy { abs(it - config.fps) }
        fpsRange = ranges.filter { it.upper == rate }.maxByOrNull { it.lower } ?: Range(rate, rate)
        val ev = chars[CC.CONTROL_AE_COMPENSATION_RANGE] ?: Range(0, 0)
        val zoom = if (Build.VERSION.SDK_INT >= 30) chars[CC.CONTROL_ZOOM_RATIO_RANGE] else null
        val stops = buildList {
            if (zoom != null && zoom.lower < 0.95f) add(zoom.lower)
            add(1f)
            if (zoom != null) addAll(listOf(2f, 5f, 10f).filter { it in zoom })
        }
        val manualFocus = CaptureRequest.CONTROL_AF_MODE_OFF in (chars[CC.CONTROL_AF_AVAILABLE_MODES] ?: intArrayOf()) &&
            CaptureRequest.LENS_FOCUS_DISTANCE in chars.availableCaptureRequestKeys
        options = CameraOptions(view, video, sizes, rate, rates, chars[CC.SENSOR_ORIENTATION] ?: 0, stops,
            cameras.values.any { it[CC.LENS_FACING] != facing && it[CC.LENS_FACING] != CC.LENS_FACING_EXTERNAL },
            ev.lower..ev.upper, chars[CC.CONTROL_AE_COMPENSATION_STEP]?.toFloat() ?: 0f,
            chars[CC.CONTROL_AE_LOCK_AVAILABLE] == true, chars[CC.FLASH_INFO_AVAILABLE] == true,
            if (manualFocus) chars[CC.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f else 0f,
            chars[CC.LENS_INFO_FOCUS_DISTANCE_CALIBRATION] == CC.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED)
        report(options)
        texture.setDefaultBufferSize(view.width, view.height)
        preview = Surface(texture)
        jpeg = jpg?.let { ImageReader.newInstance(it.width, it.height, ImageFormat.JPEG, 2) }
        manager.openCamera(camera.key, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (generation != token) return camera.close()
                device = camera
                guarded { configure(jpeg?.surface, onReady) }
            }
            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                if (generation == token) fail("Camera disconnected.")
            }
            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                if (generation == token) fail("Camera unavailable (error $error). Close other camera apps and retry.")
            }
        }, handler)
    }

    private inline fun guarded(block: () -> Unit) {
        try { block() } catch (e: Exception) { fail(e.message ?: "Camera operation failed.") }
    }

    private fun configure(extra: Surface?, done: () -> Unit) {
        val id = ++sequence
        session?.close()
        session = null
        val camera = checkNotNull(device)
        camera.createCaptureSession(listOfNotNull(preview, extra), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(value: CameraCaptureSession) {
                if (id != sequence) return value.close()
                session = value
                guarded {
                    if (recorder != null) done()
                    else {
                        ready = done
                        repeatRequest()
                    }
                }
            }
            override fun onConfigureFailed(value: CameraCaptureSession) {
                value.close()
                if (id == sequence) fail("Unsupported camera configuration. Try a smaller frame size.")
            }
        }, handler)
    }

    private fun request(template: Int): CaptureRequest.Builder {
        val request = checkNotNull(device).createCaptureRequest(template)
        with(request) {
            val modes = chars[CC.CONTROL_AF_AVAILABLE_MODES] ?: intArrayOf()
            val af = if (jpeg == null) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            val focus = controls.focus
            if (focus != null && options.maxDiopters > 0f) {
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                set(CaptureRequest.LENS_FOCUS_DISTANCE, focus.coerceIn(0f, options.maxDiopters))
            } else if (af in modes) set(CaptureRequest.CONTROL_AF_MODE, af)
            if (jpeg == null) set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            if (options.canLock) set(CaptureRequest.CONTROL_AE_LOCK, controls.locked)
            if (chars[CC.CONTROL_AWB_LOCK_AVAILABLE] == true) set(CaptureRequest.CONTROL_AWB_LOCK, controls.locked)
            if (options.flash) set(CaptureRequest.FLASH_MODE,
                if (controls.torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            if (options.step > 0) set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, controls.ev.coerceIn(options.ev))
            if (Build.VERSION.SDK_INT >= 30 && options.zoom.size > 1) set(CaptureRequest.CONTROL_ZOOM_RATIO, controls.zoom)
            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        }
        return request
    }

    fun update(value: Controls) {
        controls = value
        if (session != null) repeatRequest()
    }

    private val callback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureSequenceCompleted(source: CameraCaptureSession, id: Int, frame: Long) {
            if (source === session && id == repeatingId) completeDrain()
        }

        override fun onCaptureSequenceAborted(source: CameraCaptureSession, id: Int) {
            if (source === session && id == repeatingId) completeDrain()
        }

        override fun onCaptureCompleted(source: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (source !== session) return
            guarded {
                if (recording) ledger?.capture(result)
                val t = now()
                if (t - lastMeter > 0.20) {
                    val focal = result[CaptureResult.LENS_FOCAL_LENGTH]
                    if (controls.zoom == 1f && options.zoom.size > 1) oneXFocal = focal
                    meter(Readout(result[CaptureResult.SENSOR_SENSITIVITY], result[CaptureResult.SENSOR_EXPOSURE_TIME],
                        focal, result[CaptureResult.LENS_APERTURE]))
                    lastMeter = t
                }
                ready?.let { ready = null; it() }
            }
        }
    }

    private fun repeatRequest() {
        val builder = request(if (recording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
        builder.addTarget(checkNotNull(preview))
        if (recording) builder.addTarget(checkNotNull(recorder).surface)
        repeatingId = checkNotNull(session).setRepeatingRequest(builder.build(), callback, handler)
    }

    // Encoded frames can reach MediaRecorder before their TotalCaptureResults.
    // Leave the session, recorder and ledger alive until Camera2 delivers the tail.
    // All callbacks run on this handler, so blocking it would lose those results.
    fun afterLastFrame(action: () -> Unit) {
        if (!recording) return action()
        afterDrain.addLast(action)
        if (afterDrain.size > 1) return
        handler.postDelayed(drainTimeout, 1500)
        try {
            checkNotNull(session).stopRepeating()
        } catch (_: CameraAccessException) {
            completeDrain()
        } catch (_: IllegalStateException) {
            completeDrain()
        }
    }

    private fun completeDrain() {
        if (afterDrain.isEmpty()) return
        handler.removeCallbacks(drainTimeout)
        val pending = afterDrain.toList()
        afterDrain.clear()
        pending.forEach { it() }
    }

    private fun rotation(display: Int) = (options.sensorOrientation + (if (config.front) display else -display) + 360) % 360

    fun photograph(bundle: Recording, display: Int, onDone: () -> Unit) {
        val reader = checkNotNull(jpeg)
        val id = sequence
        reader.setOnImageAvailableListener({ source ->
            if (id != sequence) return@setOnImageAvailableListener
            guarded {
                val image = source.acquireNextImage() ?: return@guarded
                image.use {
                    val bytes = it.planes[0].buffer
                    val folder = bundle.directory.resolve("plates").apply { mkdirs() }
                    folder.resolve("clean_plate_01.jpg").outputStream().channel.use { channel ->
                        while (bytes.hasRemaining()) channel.write(bytes)
                    }
                    folder.writeJson("clean_plate_01.json", JSONObject().put("camera_timestamp_ns", it.timestamp)
                        .put("width", it.width).put("height", it.height).put("rotation", rotation(display))
                        .put("zoom", controls.zoom.toDouble()).put("camera", if (config.front) "face" else "back"))
                }
                source.setOnImageAvailableListener(null, null)
                onDone()
            }
        }, handler)
        val builder = request(CameraDevice.TEMPLATE_STILL_CAPTURE)
        builder.addTarget(reader.surface)
        builder.set(CaptureRequest.JPEG_ORIENTATION, rotation(display))
        builder.set(CaptureRequest.JPEG_QUALITY, 98.toByte())
        checkNotNull(session).capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                if (id == sequence) fail("Still capture failed.")
            }
        }, handler)
    }

    fun start(bundle: Recording, display: Int, mic: Boolean, started: () -> Unit) {
        config = config.copy(mic = mic)
        val video = options.video
        val angle = rotation(display)
        val file = bundle.directory.resolve(if (config.front) "take/face.mp4" else "take/back.mp4")
        file.parentFile!!.mkdirs()
        output = file
        val media = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        recorder = media
        val token = generation
        with(media) {
            if (config.mic) setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setVideoSize(video.width, video.height)
            setVideoFrameRate(options.fps)
            setVideoEncodingBitRate((video.width * video.height * options.fps * 0.28).toInt().coerceIn(6_000_000, 100_000_000))
            setVideoEncoder(if (config.hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
            if (config.mic) {
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(48000)
                setAudioEncodingBitRate(192000)
            }
            setOrientationHint(angle)
            setOutputFile(file.absolutePath)
            setOnErrorListener { _, _, _ -> handler.post { if (generation == token && recorder === media) fail("Video encoder stopped.") } }
            setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED)
                    handler.post { if (generation == token && recorder === media) fail("Video file size limit reached.") }
            }
            prepare()
        }
        bundle.info.put("audio_enabled", config.mic).put("codec", if (config.hevc) "hevc" else "h264")
        configure(media.surface) {
            ledger = FrameLedger(bundle.directory, chars, video, config.front, options.fps, angle, oneXFocal)
            media.start()
            recording = true
            repeatRequest()
            started()
        }
    }

    fun peak() = if (recording && config.mic) ((recorder?.maxAmplitude ?: 0) / 32767f).coerceIn(0f, 1f) else 0f

    fun stop(): List<String> {
        val warnings = mutableListOf<String>()
        val media = recorder ?: return warnings
        ++sequence
        val active = recording
        recording = false
        session?.close()
        session = null
        try {
            if (active) media.stop()
        } catch (e: RuntimeException) {
            throw IllegalStateException("The camera could not finalize this take. Try a longer clip or a lower resolution.", e)
        } finally {
            media.release()
            recorder = null
        }
        if (active) {
            try {
                warnings += checkNotNull(ledger).finish(checkNotNull(output))
            } catch (e: Exception) {
                warnings += "Frame data incomplete: ${e.message}"
            } finally { ledger?.close(); ledger = null }
        }
        return warnings
    }

    fun close() {
        ++generation
        ++sequence
        ready = null
        recording = false
        session?.close()
        session = null
        device?.close()
        device = null
        recorder?.release()
        recorder = null
        ledger?.close()
        ledger = null
        output = null
        jpeg?.close()
        jpeg = null
        preview?.release()
        preview = null
        oneXFocal = null
        controls = Controls()
        completeDrain()
    }
}
