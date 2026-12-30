package dev.witness.android.scan

import android.opengl.EGLConfig
import com.google.ar.core.AugmentedFace
import com.google.ar.core.Frame
import dev.witness.android.frames.ArFrames
import java.io.File

/** The GL owner calls submit under ScanRenderer's lock. Finalization runs on
 * the capture thread, after the last swap and after detaching the EGL window. */
internal class TrackedTake(private val root: File, private val format: ArFormat, mic: Boolean) {
    private val take = root.resolve("take").apply { mkdirs() }
    private val file = take.resolve(if (format.front) "face.mp4" else "back.mp4")
    private val frames = with(format) { ArFrames(root, front, width, height, fps, rotation, mic) }
    private val movie = try {
        with(format) { TakeMovie(file, width, height, fps, rotation, mic) }
    } catch (e: Exception) {
        frames.close()
        throw e
    }
    private var window: MovieWindow? = null
    private var faces: FaceWriter? = null
    val faceCount get() = faces?.count ?: 0
    val peak get() = movie.peak

    fun submit(frame: Frame, face: AugmentedFace?, timeNs: Long, config: EGLConfig,
               background: CameraBackground, previewWidth: Int, previewHeight: Int) {
        movie.failure?.let { throw it }
        val target = window ?: MovieWindow(config, movie.surface).also { window = it }
        target.submit(background, timeNs, format, previewWidth, previewHeight)
        frames.add(frame, timeNs)
        if (format.front) {
            val mesh = faces ?: FaceWriter(root).also { faces = it }
            mesh.capture(face, timeNs)
        }
    }

    fun releaseWindow() {
        window?.close()
        window = null
    }

    fun finish(): List<String> {
        val warnings = mutableListOf<String>()
        fun collect(label: String, complete: () -> List<String>) {
            try { warnings += complete() }
            catch (e: Exception) { warnings += "$label incomplete. ${e.message.orEmpty()}" }
        }
        collect("Video") { movie.finish() }
        collect("Camera metadata") { frames.finish(movie.frameTimesNs) }
        faces?.let { collect("Face mesh") { it.finish() } }
        if (movie.frameTimesNs.isEmpty() || file.length() == 0L) warnings += "No video frames were saved."
        return warnings
    }
}
