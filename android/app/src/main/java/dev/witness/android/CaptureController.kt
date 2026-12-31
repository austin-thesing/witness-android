package dev.witness.android

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.compose.runtime.*
import dev.witness.android.scan.ScanRenderer
import dev.witness.android.sensors.MotionRecorder
import dev.witness.android.sound.SoundRecorder
import java.io.File

enum class Phase { IDLE, STARTING, RECORDING, SAVING }
enum class TakeTracking(val label: String, val title: String) {
    OFF("Standard", "Take"), DEPTH("+ Depth", "Take + Depth"), FACE("+ Face", "Take + Face")
}

val SoundRecorder.Kind.label get() = when (this) {
    SoundRecorder.Kind.ROOM_TONE -> "Room tone"
    SoundRecorder.Kind.WILD -> "Wild track"
    SoundRecorder.Kind.CLAP -> "Clap"
}

class CaptureController(private val context: Context) {
    val root = File(context.filesDir, "Witness")
    private val prefs = context.getSharedPreferences("capture", Context.MODE_PRIVATE)
    var slate by mutableStateOf(Slate(prefs.getString("scene", null) ?: "01", prefs.getString("shot", null) ?: "A",
        prefs.getInt("take", 1), prefs.getString("notes", null).orEmpty()))
        private set
    fun editSlate(next: Slate) {
        slate = next
        prefs.edit().putString("scene", next.scene).putString("shot", next.shot)
            .putInt("take", next.take).putString("notes", next.notes).apply()
    }

    var mode by mutableStateOf(Mode.TAKE)
    var tracking by mutableStateOf(TakeTracking.OFF)
        private set
    val trackedTake get() = mode == Mode.TAKE && tracking != TakeTracking.OFF
    var arFormat by mutableStateOf<dev.witness.android.scan.ArFormat?>(null)

    fun selectTracking(value: TakeTracking) {
        if (busy || value == tracking) return
        tracking = value
        if (value != TakeTracking.OFF) settings = settings.copy(front = value == TakeTracking.FACE)
        problem = null
        notice = null
        arFormat = null
        scanHasImage = false
        scanReady = false
        cameraReady = false
        retry++
    }
    private var videoConfig by mutableStateOf(VideoSettings(
        height = prefs.getInt("height", 1080), fps = prefs.getInt("fps", 30),
        hevc = prefs.getBoolean("hevc", false), mic = prefs.getBoolean("mic", true),
    ))
    var settings: VideoSettings
        get() = videoConfig
        set(value) {
            if (value.front != videoConfig.front) controls = Controls()
            videoConfig = value
            prefs.edit().putInt("height", value.height).putInt("fps", value.fps)
                .putBoolean("hevc", value.hevc).putBoolean("mic", value.mic).apply()
        }
    var soundKind by mutableStateOf(SoundRecorder.Kind.ROOM_TONE)
    var controls by mutableStateOf(Controls())
        private set
    var capabilities by mutableStateOf<CameraOptions?>(null)
    var readout by mutableStateOf<Readout?>(null)
    var cameraReady by mutableStateOf(false)
    var scanReady by mutableStateOf(false)
    var scanStatus by mutableStateOf("Checking AR services…")
    var scanHasImage by mutableStateOf(false)
    var scanDepth by mutableStateOf(true)
    var canRetryWithoutDepth by mutableStateOf(false)
    var scanRenderer: ScanRenderer? = null
    var problem by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var retry by mutableIntStateOf(0)
    var phase by mutableStateOf(Phase.IDLE)
        private set
    var began by mutableDoubleStateOf(0.0)
    var markers by mutableIntStateOf(0)
    var peak by mutableFloatStateOf(0f)
    var lastSaved by mutableStateOf<File?>(null)
    var reviewWarning by mutableStateOf(false)
    val busy get() = phase != Phase.IDLE
    val recording get() = phase == Phase.RECORDING

    private val thread = HandlerThread("Witness capture").apply { start() }
    private val io = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private var bundle: Recording? = null
    val activeBundle: File? get() = bundle?.directory
    private var audio: SoundRecorder? = null
    private var motion: MotionRecorder? = null
    private var scanning: ScanRenderer? = null
    private val camera = CameraEngine(context, io,
        { options -> main.post { capabilities = options } },
        { sample -> main.post { readout = sample } },
        { message -> failure(message) })

    private fun execute(action: () -> Unit) {
        io.post {
            try { action() } catch (e: Exception) { failure(e.message ?: e.javaClass.simpleName) }
        }
    }

    private fun failure(message: String) {
        if (bundle != null) finish(message)
        else {
            camera.close()
            main.post {
                cameraReady = false
                phase = Phase.IDLE
                problem = message
            }
        }
    }

    fun attach(texture: SurfaceTexture, plate: Boolean, config: VideoSettings) {
        cameraReady = false
        problem = null
        capabilities = null
        readout = null
        // Measure one frame at 1× before restoring the lens and compensation.
        // Locks and the torch describe the previous session only.
        controls = controls.copy(locked = false, torch = false)
        val restored = controls
        execute {
            camera.afterLastFrame {
                try {
                    camera.open(texture, config, plate) {
                        if (restored != Controls()) camera.update(restored)
                        main.post { cameraReady = true }
                    }
                } catch (e: Exception) {
                    failure(e.message ?: "Could not open camera")
                }
            }
        }
    }

    fun detach(texture: SurfaceTexture) {
        cameraReady = false
        if (!io.post {
            camera.afterLastFrame {
                if (bundle?.mode == Mode.TAKE || bundle?.mode == Mode.PLATE) finish("Preview closed")
                camera.close()
                texture.release()
            }
        }) texture.release()
    }

    fun adjust(next: Controls) {
        controls = next
        execute {
            camera.update(next)
        }
    }

    fun capture(display: Int, micGranted: Boolean) {
        if (recording) return stop()
        if (busy) return
        val part = mode
        val scene = slate
        val video = settings.copy(mic = settings.mic && micGranted)
        val kind = soundKind
        val tracked = trackedTake
        val renderer = scanRenderer
        val name = when (part) {
            Mode.TAKE -> tracking.title
            Mode.SCAN -> "Scan"
            Mode.PLATE -> "Clean plate"
            Mode.AUDIO -> kind.label
        }
        phase = Phase.STARTING
        reviewWarning = false
        markers = 0
        notice = null
        peak = 0f
        execute {
            check(context.filesDir.usableSpace > 64L * 1024 * 1024) { "Free up at least 64 MB to record." }
            val item = Recording(root, part, scene, "$name · ${scene.code}")
            bundle = item
            if (part == Mode.TAKE || part == Mode.SCAN) {
                motion = MotionRecorder(context)
                runCatching { motion?.start(item.directory) }.onFailure { item.warnings += "Motion unavailable" }
            }
            when (part) {
                Mode.TAKE -> if (tracked) {
                    scanning = checkNotNull(renderer) { "Camera not ready" }
                    item.info.put("take_tracking", if (video.front) "face_mesh" else "depth")
                    renderer.start(item.directory, video.mic)
                    live(item)
                } else camera.start(item, display, video.mic) { live(item) }
                Mode.PLATE -> {
                    item.begin()
                    camera.photograph(item, display) { finish() }
                }
                Mode.AUDIO -> {
                    val sound = SoundRecorder()
                    audio = sound
                    sound.start(item.directory, kind) { reason -> io.post { if (bundle === item) finish(reason) } }
                    live(item)
                }
                Mode.SCAN -> {
                    scanning = checkNotNull(renderer) { "Tracking not ready" }
                    renderer.start(item.directory)
                    live(item)
                }
            }
            io.postDelayed({
                if (bundle === item && (part == Mode.PLATE || !item.info.has("started_host_s"))) {
                    finish("Capture timed out")
                }
            }, 12000)
        }
    }

    private fun live(item: Recording) {
        item.begin()
        val time = now()
        item.info.put("started_host_s", time)
        main.post {
            if (phase == Phase.STARTING) {
                began = time
                phase = Phase.RECORDING
            }
        }
        fun sample(count: Int) {
            if (bundle !== item) return
            if (count % 20 == 0 && context.filesDir.usableSpace < 48L * 1024 * 1024) {
                finish("Stopped because storage is low")
                return
            }
            val level = audio?.peak ?: scanning?.peak ?: runCatching { camera.peak() }.getOrDefault(0f)
            main.post { peak = level }
            io.postDelayed({ sample(count + 1) }, 80)
        }
        sample(0)
    }

    fun mark() {
        if (!recording) return
        val index = ++markers
        val time = now()
        execute { bundle?.event("marker", "Mark $index", index.toString(), time) }
    }

    fun stop(reason: String? = null) {
        if (phase != Phase.RECORDING && phase != Phase.STARTING) return
        phase = Phase.SAVING
        io.post {
            val item = bundle ?: return@post
            camera.afterLastFrame { if (bundle === item) finish(reason) }
        }
    }

    private fun finish(reason: String? = null) {
        val item = bundle ?: return
        bundle = null
        val time = now()
        main.post { phase = Phase.SAVING }
        var error = reason
        if (reason != null) item.warnings += reason
        try {
            when (item.mode) {
                Mode.TAKE -> item.warnings += scanning?.stop() ?: camera.stop()
                Mode.AUDIO -> item.warnings += audio?.stop().orEmpty()
                Mode.SCAN -> item.warnings += scanning?.stop().orEmpty()
                Mode.PLATE -> Unit
            }
        } catch (e: Exception) {
            error = e.message ?: "Could not save capture."
            item.warnings += error
        } finally {
            audio = null
            scanning = null
            if (item.mode == Mode.TAKE || item.mode == Mode.PLATE) camera.close()
            runCatching { motion?.stop() }.onSuccess { item.warnings += it.orEmpty() }
                .onFailure { item.warnings += "Motion data incomplete" }
            motion = null
        }
        val useful = item.directory.bundleFiles().any {
            (it.extension in listOf("mp4", "jpg", "wav", "ply") && it.length() > 0) ||
                (it.name == "path.csv" && it.bufferedReader().use { input -> input.readLine(); input.readLine() != null })
        }
        try {
            if (useful) item.finish(time)
            else {
                if (error == null) error = "No samples were captured. Try again."
                // Discard only an empty capture created in this session.
                if (item.directory.bundleFiles().none { it.extension in listOf("mp4", "jpg", "wav", "bin") && it.length() > 0 })
                    item.directory.deleteRecursively()
            }
        } catch (e: Exception) {
            error = "Partial capture in Library. ${e.message.orEmpty()}"
        }
        main.post {
            phase = Phase.IDLE
            if ((item.mode == Mode.TAKE && !item.info.has("take_tracking")) || item.mode == Mode.PLATE) {
                cameraReady = false
                retry++
            }
            if (useful) {
                lastSaved = item.directory
                if (item.mode == Mode.TAKE) editSlate(item.slate.copy(take = item.slate.take + 1))
            }
            reviewWarning = useful && (error != null || item.warnings.isNotEmpty())
            notice = error ?: item.warnings.firstOrNull()?.let(::issueLabel) ?: "Saved · ${item.title}"
        }
    }

    fun dispose() {
        stop()
        io.post { camera.afterLastFrame { camera.close(); thread.quitSafely() } }
    }
}
