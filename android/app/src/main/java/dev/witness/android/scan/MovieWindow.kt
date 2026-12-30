package dev.witness.android.scan

import android.opengl.EGL14.*
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES20.glViewport
import android.view.Surface

/** Draw the same camera frame to an encoder, with the sensor geometry intact.
 * Never leave this window current between submissions, even on a failed swap. */
internal class MovieWindow(config: EGLConfig, surface: Surface) {
    private val display = eglGetCurrentDisplay()
    private val window = eglCreateWindowSurface(display, config, surface, intArrayOf(EGL_NONE), 0)

    init {
        check(window != EGL_NO_SURFACE) { "Could not connect the video encoder." }
    }

    fun submit(background: CameraBackground, timeNs: Long, format: ArFormat, previewWidth: Int, previewHeight: Int) {
        val preview = eglGetCurrentSurface(EGL_DRAW)
        val context = eglGetCurrentContext()
        check(eglMakeCurrent(display, window, window, context)) { "Video surface unavailable." }
        try {
            glViewport(0, 0, format.width, format.height)
            background.drawMovie()
            check(EGLExt.eglPresentationTimeANDROID(display, window, timeNs))
            check(eglSwapBuffers(display, window)) { "Video encoder stopped." }
        } finally {
            check(eglMakeCurrent(display, preview, preview, context)) { "Could not restore the preview." }
            glViewport(0, 0, previewWidth, previewHeight)
        }
    }

    fun close() { eglDestroySurface(display, window) }
}

data class ArFormat(val front: Boolean, val width: Int, val height: Int, val fps: Int, val rotation: Int)
