package dev.witness.android.scan

import com.google.ar.core.AugmentedFace
import com.google.ar.core.TrackingState
import dev.witness.android.writeJson
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One front camera face per video frame. ARCore owns its buffers until the
 * next update. Only snapshots of the tracked face cross the GL thread boundary.
 */
internal class FaceWriter(root: File) {
    private val directory = root.resolve("face")
    private val queue = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(16))
    private var topology: Topology? = null
    private var submitted = 0
    private var invalid = 0
    private var dropped = 0
    private var lastTime = Long.MIN_VALUE
    private var index: BufferedWriter? = null
    private var vertices: OutputStream? = null
    @Volatile private var writeError: String? = null
    @Volatile var count = 0
        private set

    private class Topology(val uv: FloatArray, val triangles: ShortArray)

    fun capture(face: AugmentedFace?, timeNs: Long) {
        val frame = submitted++
        if (face == null || writeError != null) return
        try {
            if (face.trackingState != TrackingState.TRACKING) return
            val pose = FloatArray(16).also { face.centerPose.toMatrix(it, 0) }
            snapshot(frame, timeNs, pose, face.meshVertices) {
                Topology(face.meshTextureCoordinates.copyFloats(), face.meshTriangleIndices.copyShorts())
            }
        } catch (_: RuntimeException) {
            // Transient face loss must not interrupt the accompanying video.
            invalid++
        }
    }

    private fun FloatBuffer.copyFloats() = FloatArray(remaining()).also { duplicate().get(it) }
    private fun ShortBuffer.copyShorts() = ShortArray(remaining()).also { duplicate().get(it) }

    private fun snapshot(frame: Int, timeNs: Long, pose: FloatArray, mesh: FloatBuffer,
                         readTopology: () -> Topology) {
        val xyz = mesh.copyFloats()
        require(timeNs > lastTime && pose.size == 16 && pose.all { it.isFinite() })
        require(xyz.isNotEmpty() && xyz.size % 3 == 0 && xyz.all { it.isFinite() })
        val n = xyz.size / 3
        // UVs and triangle indices are immutable for an ARCore session.
        val layout = topology ?: readTopology().also {
            require(it.uv.size == n * 2 && it.uv.all { v -> v.isFinite() })
            require(it.triangles.isNotEmpty() && it.triangles.size % 3 == 0)
            require(it.triangles.all { i -> (i.toInt() and 0xffff) < n })
            topology = it
        }
        require(layout.uv.size == n * 2)
        lastTime = timeNs
        try {
            queue.execute {
                if (writeError != null) return@execute
                try {
                    if (vertices == null) open(layout)
                    write(frame, timeNs, pose, xyz)
                } catch (e: Exception) {
                    writeError = "Face mesh write failed: ${e.message}"
                }
            }
        } catch (_: RejectedExecutionException) {
            dropped++
        }
    }

    private fun buffer(bytes: Int) = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN)

    private fun open(layout: Topology) {
        directory.mkdirs()
        val uv = buffer(layout.uv.size * Float.SIZE_BYTES)
        uv.asFloatBuffer().put(layout.uv)
        directory.resolve("uv.bin").writeBytes(uv.array())
        val triangles = buffer(layout.triangles.size * Short.SIZE_BYTES)
        triangles.asShortBuffer().put(layout.triangles)
        directory.resolve("triangles.bin").writeBytes(triangles.array())
        index = directory.resolve("frames.csv").bufferedWriter()
        index!!.write("frame,t,offset,bytes," + List(16) { "m${it % 4}${it / 4}" }.joinToString(",") + "\n")
        vertices = directory.resolve("vertices.bin").outputStream().buffered()
    }

    private fun write(frame: Int, timeNs: Long, pose: FloatArray, xyz: FloatArray) {
        // ARCore supplies face-local vertices. The selfie camera's display-oriented
        // pose is identity. Apply the center pose once, without preview mirroring.
        val bytes = xyz.size * Float.SIZE_BYTES
        val out = buffer(bytes)
        for (i in xyz.indices step 3) {
            val x = xyz[i]
            val y = xyz[i + 1]
            val z = xyz[i + 2]
            for (r in 0..2) {
                out.putFloat(pose[r] * x + pose[r + 4] * y + pose[r + 8] * z + pose[r + 12])
            }
        }
        vertices!!.write(out.array())
        index!!.write("$frame,${timeNs / 1e9},${count.toLong() * bytes},$bytes,${pose.joinToString(",")}\n")
        count++
    }

    /** Stop submitting frames before calling this from the capture I/O thread. */
    fun finish(): List<String> {
        queue.shutdown()
        check(queue.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS))
        val warnings = mutableListOf<String>()
        writeError?.let { warnings += it }
        for (stream in listOf(index, vertices)) {
            try { stream?.close() } catch (e: Exception) { warnings += "Face file incomplete: ${e.message}" }
        }
        val missing = submitted - count
        if (count == 0) warnings += "No face mesh captured"
        else if (missing > 0) warnings += "Face mesh missing on $missing video frames"
        if (invalid > 0) warnings += "Invalid face samples: $invalid"
        if (dropped > 0) warnings += "Face samples dropped during storage backlog: $dropped"
        try {
            val info = JSONObject().put("kind", "face").put("source", "ARCore Augmented Faces")
                .put("clock_domain", "android_elapsed_realtime")
                .put("frames", count).put("missing", missing).put("dropped", dropped).put("invalid", invalid)
                .put("health_issues", JSONArray(warnings))
            if (count > 0) {
                val layout = checkNotNull(topology)
                info.put("vertex_count", layout.uv.size / 2).put("triangle_count", layout.triangles.size / 3)
                    .put("frames.csv", "Zero-based submitted video frame, host seconds, byte offset and size in vertices.bin, column-major face-to-camera matrix already applied")
                    .put("vertices.bin", "float32 XYZ metres, display-oriented front camera space, +X right +Y up -Z forward, unmirrored")
                    .put("uv.bin", "float32 UV pairs, ARCore face texture atlas")
                    .put("triangles.bin", "uint16 zero-based index triplets, counterclockwise")
                    .put("byte_order", "little_endian")
            }
            directory.writeJson("info.json", info)
        } catch (e: Exception) {
            warnings += "Face metadata unavailable: ${e.message}"
        }
        return warnings
    }
}
