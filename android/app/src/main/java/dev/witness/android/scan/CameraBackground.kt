package dev.witness.android.scan

import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES20.*
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** Lives for one GL context. ARCore populates the external texture on update(). */
internal class CameraBackground {
    private val vertices = directFloats().apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        rewind()
    }
    private val uv = directFloats()
    private val movieUv = directFloats()
    private var hasUv = false
    private val program = glCreateProgram()
    val texture = IntArray(1).also { glGenTextures(1, it, 0) }[0]

    init {
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        attach(GL_VERTEX_SHADER, """
            attribute vec2 position;
            attribute vec2 texCoord;
            varying vec2 uv;
            void main() {
                gl_Position = vec4(position, 0.0, 1.0);
                uv = texCoord;
            }
        """)
        attach(GL_FRAGMENT_SHADER, """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES camera;
            varying vec2 uv;
            void main() { gl_FragColor = texture2D(camera, uv); }
        """)
        glBindAttribLocation(program, 0, "position")
        glBindAttribLocation(program, 1, "texCoord")
        glLinkProgram(program)
        val status = IntArray(1)
        glGetProgramiv(program, GL_LINK_STATUS, status, 0)
        check(status[0] == GL_TRUE) { glGetProgramInfoLog(program) }
        glUseProgram(program)
        glUniform1i(glGetUniformLocation(program, "camera"), 0)
    }

    fun draw(frame: Frame) {
        if (!hasUv || frame.hasDisplayGeometryChanged()) {
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, vertices,
                Coordinates2d.TEXTURE_NORMALIZED, uv
            )
            // Expand the unrotated CPU image axes to cover the full texture.
            // Neither the crop nor the selfie mirror of the preview belongs in the MP4.
            val coords = FloatArray(8)
            frame.transformCoordinates2d(Coordinates2d.IMAGE_NORMALIZED,
                floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f), Coordinates2d.TEXTURE_NORMALIZED, coords)
            for (i in coords.indices) movieUv.put(i, if (coords[i] < .5f) 0f else 1f)
            hasUv = true
        }
        render(uv)
    }

    fun drawMovie() = render(movieUv)

    private fun render(uv: FloatBuffer) {
        glUseProgram(program)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, vertices)
        glVertexAttribPointer(1, 2, GL_FLOAT, false, 0, uv)
        glEnableVertexAttribArray(0)
        glEnableVertexAttribArray(1)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        glDisableVertexAttribArray(0)
        glDisableVertexAttribArray(1)
    }

    private fun attach(type: Int, source: String) {
        val shader = glCreateShader(type)
        glShaderSource(shader, source.trimIndent())
        glCompileShader(shader)
        val status = IntArray(1)
        glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0)
        check(status[0] == GL_TRUE) { glGetShaderInfoLog(shader) }
        glAttachShader(program, shader)
        glDeleteShader(shader)
    }

    private fun directFloats(): FloatBuffer =
        ByteBuffer.allocateDirect(8 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()
}
