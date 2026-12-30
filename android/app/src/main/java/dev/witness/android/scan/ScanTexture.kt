package dev.witness.android.scan

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14.*
import android.opengl.EGLConfig
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.TextureView
import com.google.ar.core.Session

/** A TextureView can be composed and clipped in the same hierarchy as the camera overlays.
 * Bind ARCore updates to the lifetime of its actual surface, on one EGL thread.
 */
class ScanTexture(
    context: Context,
    private val session: Session,
    private val renderer: ScanRenderer,
    private val onFailure: (String) -> Unit,
    private val onFirstImage: () -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {
    private val thread = HandlerThread("Witness AR").apply { start() }
    private val gl = Handler(thread.looper)
    private var display = EGL_NO_DISPLAY
    private var window = EGL_NO_SURFACE
    private var eglContext = EGL_NO_CONTEXT
    @Volatile private var current: SurfaceTexture? = null
    @Volatile private var closed = false
    private var shown = false

    init { surfaceTextureListener = this }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        if (closed) return
        current = surface
        gl.post {
            if (current !== surface) return@post
            try {
                display = eglGetDisplay(EGL_DEFAULT_DISPLAY)
                check(display != EGL_NO_DISPLAY && eglInitialize(display, null, 0, null, 0))
                val config = arrayOfNulls<EGLConfig>(1)
                val count = IntArray(1)
                val spec = intArrayOf(EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                    EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8,
                    EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, 0x3142 /* EGL_RECORDABLE_ANDROID */, 1, EGL_NONE)
                check(eglChooseConfig(display, spec, 0, config, 0, 1, count, 0) && count[0] > 0)
                eglContext = eglCreateContext(display, config[0], EGL_NO_CONTEXT,
                    intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE), 0)
                check(eglContext != EGL_NO_CONTEXT)
                window = eglCreateWindowSurface(display, config[0], surface, intArrayOf(EGL_NONE), 0)
                check(window != EGL_NO_SURFACE && eglMakeCurrent(display, window, window, eglContext))
                renderer.create(config[0]!!)
                renderer.resize(width, height)
                draw(surface)
            } catch (e: Exception) {
                Log.e("WitnessScan", "EGL initialization failed: ${eglGetError()}", e)
                if (current === surface) onFailure("Could not start the 3D preview. Try again.")
            }
        }
    }

    private fun draw(surface: SurfaceTexture) {
        if (current !== surface || renderer.failed) return
        renderer.drawFrame()
        if (current !== surface) return
        if (eglSwapBuffers(display, window)) gl.post { draw(surface) }
        else if (current === surface) onFailure("3D preview interrupted. Try again.")
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        gl.post { if (current === surface) renderer.resize(width, height) }
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        if (!closed && !shown && renderer.hasFrame) {
            shown = true
            onFirstImage()
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        current = null
        if (closed) return true
        return !gl.post { destroyEgl(); surface.release() }
    }

    private fun destroyEgl() {
        if (display == EGL_NO_DISPLAY) return
        renderer.releaseWindow()
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT)
        if (window != EGL_NO_SURFACE) eglDestroySurface(display, window)
        if (eglContext != EGL_NO_CONTEXT) eglDestroyContext(display, eglContext)
        eglTerminate(display)
        eglReleaseThread()
        window = EGL_NO_SURFACE
        eglContext = EGL_NO_CONTEXT
        display = EGL_NO_DISPLAY
    }

    fun close() {
        if (closed) return
        closed = true
        current = null
        gl.post {
            renderer.beforePause()
            runCatching { session.pause() }
            destroyEgl()
            session.close()
            thread.quitSafely()
        }
    }
}
