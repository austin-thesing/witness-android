package dev.witness.android.scan

import android.opengl.GLES20
import android.opengl.EGLConfig
import com.google.ar.core.AugmentedFace
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.google.ar.core.Camera
import com.google.ar.core.CameraIntrinsics
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.ImageMetadata
import com.google.ar.core.RecordingConfig
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.MetadataNotFoundException
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.SessionPausedException
import java.io.File

class ScanRenderer(
    private val session: Session,
    private val rotation: Int,
    private val onState: (String, Boolean) -> Unit,
    private val onError: (String) -> Unit,
    private val cameraRealtime: Boolean? = null,
    private val format: ArFormat? = null,
) {
    private lateinit var background: CameraBackground
    private lateinit var eglConfig: EGLConfig
    private var previewWidth = 0
    private var previewHeight = 0
    @Volatile private var take: TrackedTake? = null
    val peak get() = take?.peak ?: 0f
    private val lock = Any()
    private var writer: ScanWriter? = null
    private var clock = ScanClock(cameraRealtime)
    private var nextGeometryNs = 0L
    @Volatile private var lastFrameNs = 0L
    val hasFrame get() = lastFrameNs != 0L
    private var firstDrawNs = 0L
    private var nextStatusNs = 0L
    private var wasTracking = false
    @Volatile private var depthEnabled = false
    @Volatile var failed = false
        private set
    private var closed = false
    private var recordingSession = false
    private val videoWarnings = mutableListOf<String>()

    fun start(directory: File, mic: Boolean = false) = synchronized(lock) {
        check(!closed && !failed && writer == null && take == null) { "Tracking unavailable" }
        clock = ScanClock(cameraRealtime)
        nextGeometryNs = 0L
        nextStatusNs = 0L
        videoWarnings.clear()
        if (format != null) {
            check(format.front || depthEnabled) { "Depth is unavailable on this camera." }
            take = TrackedTake(directory, format, mic)
            if (!format.front) writer = ScanWriter(directory, true)
            return@synchronized
        }
        writer = ScanWriter(directory, depthEnabled)
        // The dataset contains the same camera stream ARCore uses for tracking.
        // It stays separate from a full-resolution Camera2 take.
        val target = directory.resolve("scan/session.mp4")
        try {
            session.startRecording(RecordingConfig(session)
                .setMp4DatasetUri(Uri.fromFile(target)).setAutoStopOnPause(true))
            recordingSession = true
        } catch (e: Exception) {
            videoWarnings += "ARCore reference video unavailable (${e.javaClass.simpleName})"
            if (target.length() == 0L) target.delete()
        }
    }

    private fun endVideo() {
        if (!recordingSession) return
        recordingSession = false
        try { session.stopRecording() }
        catch (e: Exception) { videoWarnings += "ARCore reference video incomplete" }
    }

    fun beforePause() = synchronized(lock) {
        closed = true
        endVideo()
    }

    fun stop(): List<String> {
        val (recording, movie, offset) = synchronized(lock) {
            val active = writer
            val video = take
            video?.releaseWindow()
            take = null
            writer = null
            endVideo()
            Triple(active, video, clock.estimatedOffset)
        }
        val warnings = videoWarnings.toMutableList()
        if (movie != null) warnings += movie.finish()
        if (recording != null) warnings += recording.finish(offset)
        if (movie != null && offset != null) warnings += "Camera clock offset estimated from callbacks"
        return warnings
    }

    fun releaseWindow() = synchronized(lock) { take?.releaseWindow() }

    fun create(config: EGLConfig) = render {
        eglConfig = config
        Log.d(TAG, "GL surface created")
        background = CameraBackground()
        session.setCameraTextureName(background.texture)
        depthEnabled = session.config.depthMode == Config.DepthMode.AUTOMATIC
    }

    fun resize(width: Int, height: Int) = render {
        Log.d(TAG, "GL viewport ${width}x$height")
        previewWidth = width
        previewHeight = height
        GLES20.glViewport(0, 0, width, height)
        session.setDisplayGeometry(rotation, width, height)
    }

    fun drawFrame() = render {
        if (firstDrawNs == 0L) {
            firstDrawNs = SystemClock.elapsedRealtimeNanos()
            Log.d(TAG, "Updating AR session, depth enabled: $depthEnabled")
        }
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val frame = session.update()
        val arrival = SystemClock.elapsedRealtimeNanos()
        val timestamp = frame.timestamp
        if (timestamp == 0L) {
            if (arrival > nextStatusNs) {
                Log.d(TAG, "Waiting for a camera timestamp")
                onState("Move slowly across a well-lit scene", false)
                nextStatusNs = arrival + 2_000_000_000L
            }
            return@render
        }
        if (lastFrameNs == 0L) Log.d(TAG, "First camera frame received")
        background.draw(frame)
        // An update can repeat the previous frame if the camera stalls.
        if (timestamp == lastFrameNs) return@render
        lastFrameNs = timestamp
        val camera = frame.camera
        val selfie = format?.front == true
        val face = if (selfie) session.getAllTrackables(AugmentedFace::class.java)
            .firstOrNull { it.trackingState == TrackingState.TRACKING } else null
        val tracking = if (selfie) face != null else camera.trackingState == TrackingState.TRACKING
        val recording = synchronized(lock) {
            val timeNs = if (take != null || writer != null)
                clock.toHost(timestamp, frame.androidCameraTimestamp, arrival) else 0L
            // Continue recording the picture through tracking gaps. A selfie
            // session never reports world tracking, even while a face is visible.
            take?.submit(frame, face, timeNs, eglConfig, background, previewWidth, previewHeight)
            writer?.also {
                it.failure?.let { error -> throw error }
                if (tracking) {
                    capture(it, frame, camera, timeNs)
                } else {
                    it.lostTracking()
                }
            }
        }
        if (arrival >= nextStatusNs || tracking != wasTracking) {
            val status = when {
                selfie && !tracking -> "Face out of view"
                selfie -> take?.let { "Face tracked · ${it.faceCount} meshes" } ?: "Face tracked"
                !tracking -> trackingHint(camera.trackingFailureReason)
                !depthEnabled -> "Tracking · Path only"
                recording == null -> previewDepth(frame)
                recording.depthCount == 0 -> "Move slowly for depth"
                else -> "Tracking · ${recording.depthCount} depth maps"
            }
            wasTracking = tracking
            nextStatusNs = arrival + SAMPLE_INTERVAL_NS
            onState(status, tracking)
        }
    }

    private inline fun render(block: () -> Unit) {
        if (failed) return
        try {
            block()
        } catch (_: SessionPausedException) {
            // The GL surface and camera session can resume one frame apart.
        } catch (e: Exception) {
            failed = true
            Log.e(TAG, "AR rendering failed", e)
            onError("Capture stopped. ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun previewDepth(frame: Frame): String = try {
        frame.acquireDepthImage16Bits().use { "Depth ready" }
    } catch (_: NotYetAvailableException) {
        "Move slowly for depth"
    }

    private fun capture(recording: ScanWriter, frame: Frame, camera: Camera, timeNs: Long) {
        val pose = FloatArray(16).also { camera.pose.toMatrix(it, 0) }
        val metadata = try { frame.imageMetadata } catch (_: NotYetAvailableException) { null }
        val exposure = try { metadata?.getLong(ImageMetadata.SENSOR_EXPOSURE_TIME) }
            catch (_: MetadataNotFoundException) { null }
        val iso = try { metadata?.getInt(ImageMetadata.SENSOR_SENSITIVITY) }
            catch (_: MetadataNotFoundException) { null }
        if (recording.depthEnabled) {
            // Remember every tracked frame, even between the slower depth polls.
            recording.depthHistory.remember(DepthPose(
                frame.timestamp, frame.androidCameraTimestamp, timeNs, pose, camera.textureIntrinsics.lens()
            ))
        }
        var depth: AlignedDepth? = null
        var features: Features? = null
        val sampleGeometry = timeNs >= nextGeometryNs
        if (sampleGeometry || format != null) {
            if (recording.depthEnabled) {
                try {
                    frame.acquireDepthImage16Bits().use { image ->
                        val source = recording.depthHistory.match(image.timestamp) ?: return@use
                        val plane = image.planes[0]
                        val lens = source.texture.scaledTo(image.width, image.height)
                        depth = AlignedDepth(source, DepthMap.copy(lens, plane.buffer, plane.rowStride, plane.pixelStride))
                    }
                } catch (_: NotYetAvailableException) {
                    recording.depthHistory.unavailable()
                } catch (e: RuntimeException) {
                    recording.geometryFailed("Depth unavailable: ${e.javaClass.simpleName}")
                }
            }
        }
        if (sampleGeometry) {
            nextGeometryNs = timeNs + SAMPLE_INTERVAL_NS
            try {
                frame.acquirePointCloud().use { cloud ->
                    val ids = cloud.ids
                    val points = cloud.points
                    val n = minOf(ids.remaining(), points.remaining() / 4)
                    features = Features(IntArray(n).also { ids.get(it) }, FloatArray(n * 4).also { points.get(it) })
                }
            } catch (e: RuntimeException) {
                recording.geometryFailed("Feature points unavailable: ${e.javaClass.simpleName}")
            }
        }
        val lens = if (format == null) camera.imageIntrinsics.lens()
            else camera.textureIntrinsics.lens().scaledTo(format.width, format.height)
        recording.enqueue(ScanSample(timeNs, pose, lens, exposure, iso, depth, features))
    }

    private fun CameraIntrinsics.lens(): Lens {
        val size = imageDimensions
        val focal = focalLength
        val center = principalPoint
        return Lens(size[0], size[1], focal[0], focal[1], center[0], center[1])
    }

    private fun trackingHint(reason: TrackingFailureReason) = when (reason) {
        TrackingFailureReason.INSUFFICIENT_LIGHT -> "More light needed"
        TrackingFailureReason.EXCESSIVE_MOTION -> "Move more slowly"
        TrackingFailureReason.INSUFFICIENT_FEATURES -> "Aim at a textured surface"
        TrackingFailureReason.CAMERA_UNAVAILABLE -> "Camera unavailable"
        else -> "Move slowly to track"
    }

    private companion object {
        const val TAG = "WitnessScan"
        const val SAMPLE_INTERVAL_NS = 333_333_333L
    }
}
