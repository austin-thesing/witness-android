package dev.witness.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.exceptions.*
import dev.witness.android.scan.ScanRenderer
import dev.witness.android.scan.ArFormat
import dev.witness.android.scan.ScanTexture
import kotlinx.coroutines.delay
import java.util.concurrent.Executors
import kotlin.math.*

data class Monitor(val grid: Boolean = false, val histogram: Boolean = false, val zebra: Boolean = false,
                   val guides: Boolean = false)

@Composable
fun LiveCamera(c: CaptureController, rotation: Int, monitor: Monitor) {
    val context = LocalContext.current
    val plate = c.mode == Mode.PLATE
    val config = c.settings
    val texture = remember { TextureView(context) }
    val capabilities = c.capabilities
    DisposableEffect(texture) {
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
                c.attach(surface, plate, config)
            }
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                c.detach(surface)
                return false
            }
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) = Unit
        }
        texture.surfaceTexture?.let { c.attach(it, plate, config) }
        onDispose { c.cameraReady = false }
    }
    val portrait = ((capabilities?.sensorOrientation ?: 90) - rotation * 90) % 180 != 0
    val preview = capabilities?.preview
    val ratio = preview?.let { it.width.toFloat() / it.height } ?: (16f / 9)
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val aspect = if (portrait) 1f / ratio else ratio
        val area = if (maxWidth / maxHeight > aspect) Modifier.fillMaxHeight().aspectRatio(aspect)
            else Modifier.fillMaxWidth().aspectRatio(aspect)
        Box(area) {
            AndroidView(factory = { texture }, modifier = Modifier.fillMaxSize(), update = { view ->
                view.post {
                    val w = view.width.toFloat()
                    val h = view.height.toFloat()
                    if (w > 0 && h > 0) view.setTransform(Matrix().apply {
                        if (rotation % 2 == 1) setScale(h / w, w / h, w / 2, h / 2)
                        postRotate(-rotation * 90f, w / 2, h / 2)
                    })
                }
            })
            if (c.cameraReady) {
                if (monitor.zebra || monitor.histogram) Scopes(texture, monitor)
                if (monitor.grid || monitor.guides) Guides(monitor)
            }
        }
    }
}

@Composable
private fun Guides(monitor: Monitor) {
    Canvas(Modifier.fillMaxSize()) {
        if (monitor.grid) {
            val line = Color.White.copy(.43f)
            for (i in 1..2) {
                val x = size.width * i / 3
                val y = size.height * i / 3
                drawLine(line, Offset(x, 0f), Offset(x, size.height))
                drawLine(line, Offset(0f, y), Offset(size.width, y))
            }
        }
        if (monitor.guides) {
            val bar = (size.height - size.width / 2.39f) / 2
            if (bar > 0) {
                drawRect(Color.Black.copy(.58f), size = Size(size.width, bar))
                drawRect(Color.Black.copy(.58f), Offset(0f, size.height - bar), Size(size.width, bar))
            }
        }
    }
}

@Composable
private fun BoxScope.Scopes(view: TextureView, monitor: Monitor) {
    var luma by remember { mutableStateOf(IntArray(0)) }
    val w = if (view.width > view.height) 144 else 81
    val h = if (w == 144) 81 else 144
    LaunchedEffect(view, w) {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            while (true) {
                if (view.isAvailable) {
                    view.getBitmap(bitmap)
                    val pixels = IntArray(w * h)
                    bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                    for (i in pixels.indices) {
                        val v = pixels[i]
                        pixels[i] = (54 * (v shr 16 and 255) + 183 * (v shr 8 and 255) + 19 * (v and 255)) shr 8
                    }
                    luma = pixels
                }
                delay(180)
            }
        } finally { bitmap.recycle() }
    }
    if (monitor.zebra) Canvas(Modifier.fillMaxSize()) {
        val x = size.width / w
        val y = size.height / h
        luma.forEachIndexed { i, value ->
            if (value >= 242 && (i % w + i / w) % 4 < 2)
                drawRect(Color.Black.copy(.58f), Offset((i % w) * x, (i / w) * y), Size(x + 1, y + 1))
        }
    }
    if (monitor.histogram) Canvas(Modifier.align(Alignment.BottomStart).padding(12.dp)
            .size(112.dp, 55.dp).background(Color.Black.copy(.58f)).padding(5.dp)) {
        val bins = IntArray(64)
        luma.forEach { bins[it / 4]++ }
        val top = sqrt(bins.max().toFloat().coerceAtLeast(1f))
        val dx = size.width / bins.size
        bins.forEachIndexed { i, n ->
            val height = size.height * sqrt(n.toFloat()) / top
            drawRect(Ink, Offset(i * dx, size.height - height), Size(dx, height))
        }
    }
}

private val sessionCloser = Executors.newSingleThreadExecutor()

@Composable
fun ScanPreview(c: CaptureController, activity: MainActivity, rotation: Int) {
    key(rotation) {
        var mount by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            c.scanReady = false
            c.scanStatus = "Checking AR services…"
            c.scanHasImage = false
            c.canRetryWithoutDepth = false
            c.arFormat = null
            // Present the setup instructions before ARCore's synchronous initialization.
            withFrameNanos { }
            withFrameNanos { }
            mount = true
        }
        if (mount) {
            AndroidView(
                factory = { ScanSurface(activity, c, rotation) },
                modifier = Modifier.fillMaxSize(),
                onRelease = { it.release() }
            )
            LaunchedEffect(Unit) {
                delay(10000)
                if (!c.scanHasImage && !c.busy) {
                    c.problem = "No camera image arrived. Close other camera apps and retry."
                }
            }
        }
    }
}

private class ScanSurface(
    private val activity: MainActivity,
    private val controller: CaptureController,
    displayRotation: Int,
) : android.widget.FrameLayout(activity) {
    private var active = true
    private var session: Session? = null
    private var glView: ScanTexture? = null
    private var renderer: ScanRenderer? = null

    init {
        controller.scanReady = false
        try {
            val ar = ArCoreApk.getInstance()
            if (ar.requestInstall(activity, !activity.installRequested) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                activity.installRequested = true
            } else {
                val take = controller.trackedTake
                val face = take && controller.tracking == TakeTracking.FACE
                controller.scanStatus = if (face) "Opening selfie camera…" else "Opening rear camera…"
                val s = Session(activity)
                session = s
                if (take) {
                    val facing = if (face) CameraConfig.FacingDirection.FRONT else CameraConfig.FacingDirection.BACK
                    val configs = s.getSupportedCameraConfigs(CameraConfigFilter(s).setFacingDirection(facing))
                    val config = configs.filter { it.fpsRange.upper == 30 && it.textureSize.height <= 1080 }
                        .maxByOrNull { it.textureSize.width * it.textureSize.height }
                        ?: configs.firstOrNull() ?: error("This camera doesn't support AR tracking.")
                    s.cameraConfig = config
                }
                val depthSupported = !face && s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                controller.canRetryWithoutDepth = !take && depthSupported
                if (take && !face && !depthSupported) error("This rear camera does not support AR depth. Choose Standard.")
                s.configure(Config(s).apply {
                    focusMode = Config.FocusMode.AUTO
                    updateMode = Config.UpdateMode.BLOCKING
                    if (depthSupported && (take || controller.scanDepth)) depthMode = Config.DepthMode.AUTOMATIC
                    if (take) {
                        planeFindingMode = Config.PlaneFindingMode.DISABLED
                        lightEstimationMode = Config.LightEstimationMode.DISABLED
                    }
                    if (face) augmentedFaceMode = Config.AugmentedFaceMode.MESH3D
                })
                val characteristics = runCatching {
                    val cc = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                    cc.getCameraCharacteristics(s.cameraConfig.cameraId)
                }.getOrNull()
                val realtime = characteristics?.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                val format = if (take) {
                    val sensor = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: if (face) 270 else 90
                    val angle = (sensor + (if (face) displayRotation else -displayRotation) * 90 + 360) % 360
                    val size = s.cameraConfig.textureSize
                    ArFormat(face, size.width, size.height, s.cameraConfig.fpsRange.upper, angle)
                } else null
                controller.arFormat = format
                val failure: (String) -> Unit = { message ->
                    activity.runOnUiThread {
                        if (active) { controller.scanReady = false; controller.stop(message); controller.problem = message }
                    }
                }
                val scan = ScanRenderer(s, displayRotation, { text, ready ->
                    activity.runOnUiThread {
                        if (active) {
                            controller.scanStatus = text
                            controller.scanReady = ready
                        }
                    }
                }, failure, realtime, format)
                renderer = scan
                s.resume()
                controller.scanRenderer = scan
                val gl = ScanTexture(activity, s, scan, failure) {
                    if (active) {
                        controller.scanHasImage = true
                        if (!controller.scanReady) controller.scanStatus = if (face) "Face out of view" else "Move slowly to track"
                    }
                }
                glView = gl
                addView(gl, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                android.util.Log.d("WitnessScan", "Initialized AR preview")
            }
        } catch (e: Exception) {
            android.util.Log.e("WitnessScan", "Could not start session", e)
            controller.problem = when (e) {
                is UnavailableDeviceNotCompatibleException -> "AR tracking isn’t available on this device."
                is UnavailableUserDeclinedInstallationException, is UnavailableArcoreNotInstalledException ->
                    "Install Google Play Services for AR for tracking."
                is UnavailableApkTooOldException -> "Update Google Play Services for AR for tracking."
                is CameraNotAvailableException -> "Camera busy. Wait a moment and try again."
                else -> "Tracking unavailable. ${e.message.orEmpty()}"
            }
            release()
        }
    }

    fun release() {
        if (!active) return
        active = false
        if (controller.scanRenderer === renderer) {
            controller.scanReady = false
            controller.scanHasImage = false
            controller.scanRenderer = null
        }
        glView?.close() ?: session?.let { old ->
            runCatching { old.pause() }
            sessionCloser.execute { old.close() }
        }
    }
}

@Composable
fun StatusPanel(title: String, detail: String, action: String, click: () -> Unit) {
    Column(Modifier.fillMaxSize().background(Color.Black).padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(detail, color = Muted, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(22.dp))
        Button(click) { Text(action) }
    }
}
