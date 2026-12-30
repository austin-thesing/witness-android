package dev.witness.android.scan

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Only copied arrays cross the GL thread boundary. A stalled disk cannot grow
 * the recording queue indefinitely or retain ARCore's native camera buffers. */
internal class ScanWriter(root: File, val depthEnabled: Boolean) {
    private val directory = root.resolve("scan").apply { mkdirs() }
    private val started = Instant.now()
    private val path = directory.resolve("path.csv").bufferedWriter()
    private val queue = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(32))
    private var depthFile: OutputStream? = null
    private var depthIndex: BufferedWriter? = null
    private var offset = 0L
    private var frames = 0
    private var firstNs = 0L
    private var lastNs = 0L
    private var camera: Lens? = null
    private var missed = 0
    private val points = HashMap<Int, FloatArray>()
    private val room = RoomPoints()
    private var untracked = 0
    private var geometryWarning: String? = null
    val depthHistory = DepthHistory()
    private var delayedDepth = 0
    @Volatile var depthCount = 0
        private set
    @Volatile var failure: Exception? = null
        private set

    init {
        try {
            path.write(ScanSample.HEADER)
        } catch (e: Exception) {
            path.close()
            throw e
        }
    }

    fun lostTracking() { untracked++ }
    fun geometryFailed(message: String) { geometryWarning = message }

    fun enqueue(sample: ScanSample) {
        try {
            queue.execute {
                if (failure != null) return@execute
                try {
                    write(sample)
                } catch (e: Exception) {
                    failure = e
                }
            }
        } catch (_: RejectedExecutionException) {
            missed++
            depthHistory.rejected(sample.timeNs)
        }
    }

    private fun write(sample: ScanSample) {
        path.write(sample.pathLine(frames))
        if (frames == 0) {
            firstNs = sample.timeNs
            camera = sample.camera
        }
        lastNs = sample.timeNs
        frames++
        sample.depth?.let { depth ->
            writeDepth(depth.map, depth.source.timeNs)
            // Keep the dense video depth stream. Build the preview cloud only
            // a few times a second so it doesn't delay the next write.
            if (depth.source.timeNs >= nextPointNs) {
                room.add(depth.map, depth.source.pose)
                nextPointNs = depth.source.timeNs + 333_333_333L
            }
            if (depth.source.timeNs < sample.timeNs) delayedDepth++
        }
        sample.features?.let { cloud ->
            for ((i, id) in cloud.ids.withIndex()) {
                val base = i * 4
                val previous = points[id]
                if (previous == null && points.size >= MAX_FEATURES) continue
                val confidence = cloud.points[base + 3]
                if (previous != null && previous[3] >= confidence) continue
                if ((base..base + 3).all { cloud.points[it].isFinite() }) {
                    points[id] = cloud.points.copyOfRange(base, base + 4)
                }
            }
        }
        if (frames % 30 == 0) {
            path.flush()
            depthIndex?.flush()
        }
    }

    private var nextPointNs = 0L

    private fun writeDepth(depth: DepthMap, timeNs: Long) {
        val lens = depth.lens
        if (depthCount == 0) {
            depthFile = directory.resolve("room_depth.bin").outputStream()
            depthIndex = directory.resolve("room_depth.csv").bufferedWriter()
            depthIndex!!.write("frame,t,offset,bytes,width,height,type\n")
            val calibration = JSONObject()
                .put("reference", JSONArray().put(lens.width).put(lens.height))
                .put("fx", lens.fx.toDouble()).put("fy", lens.fy.toDouble())
                .put("cx", lens.cx.toDouble()).put("cy", lens.cy.toDouble())
                .put("source", "arcore_texture_intrinsics_first_depth")
            directory.resolve("room_depth_camera.json").writeText(calibration.toString(2) + "\n")
        }
        val bytes = depth.lzfse()
        depthFile!!.write(bytes)
        depthIndex!!.write("$depthCount,${timeNs / 1e9},$offset,${bytes.size},${lens.width},${lens.height},f32\n")
        offset += bytes.size
        depthCount++
    }

    private fun writePoints(name: String, vertices: Collection<FloatArray>, confidence: Boolean) {
        val header = """
            ply
            format binary_little_endian 1.0
            comment ARCore, Y up, metres
            element vertex ${vertices.size}
            property float x
            property float y
            property float z
        """.trimIndent() + "\n" + (if (confidence) "property float confidence\n" else "") + "end_header\n"
        directory.resolve(name).outputStream().buffered().use { out ->
            out.write(header.toByteArray())
            val vertex = ByteBuffer.allocate(if (confidence) 16 else 12).order(ByteOrder.LITTLE_ENDIAN)
            for (point in vertices) {
                vertex.clear()
                for (component in point) vertex.putFloat(component)
                out.write(vertex.array())
            }
        }
    }

    fun finish(estimatedOffsetNs: Long?): List<String> {
        queue.shutdown()
        check(queue.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS))
        val warnings = mutableListOf<String>()
        fun attempt(name: String, block: () -> Unit) {
            try { block() } catch (e: Exception) { warnings += "$name: ${e.message}" }
        }
        attempt("Scan path") { path.close() }
        attempt("Depth data") { depthFile?.close() }
        attempt("Depth index") { depthIndex?.close() }
        failure?.let { warnings += "Scan write failed: ${it.message}" }
        geometryWarning?.let { warnings += it }
        if (frames == 0) warnings += "No tracked camera poses were captured"
        if (untracked > 0) warnings += "Lost tracking ($untracked missing poses)"
        if (missed > 0) warnings += "Storage could not keep up ($missed dropped)"
        if (depthEnabled && depthCount == 0) warnings += when {
            depthHistory.unmatched > 0 ->
                "No depth saved. ${depthHistory.unmatched} depth images had no matching tracked pose."
            depthHistory.unavailable > 0 ->
                "ARCore returned no depth images. Move slowly around a well-lit, textured surface."
            else -> "No depth samples were saved"
        }
        if (points.isNotEmpty()) attempt("Feature points") {
            writePoints("point_cloud.ply", points.values, confidence = true)
        }
        if (room.vertices.isNotEmpty()) attempt("Depth points") {
            writePoints("room_depth.ply", room.vertices, confidence = false)
        }
        attempt("Scan metadata") {
            val info = JSONObject()
                .put("kind", "scan").put("source", "ARCore")
                .put("started_at", started.toString()).put("completed_at", Instant.now().toString())
                .put("clock_domain", "android_elapsed_realtime")
                .put("clock_estimated", estimatedOffsetNs != null)
                .put("estimated_ar_to_host_s", estimatedOffsetNs?.div(1e9))
                .put("frames", frames).put("untracked_frames", untracked).put("dropped", missed)
                .put("drops_by_stream", JSONObject().put("scan", missed))
                .put("seconds", (lastNs - firstNs) / 1e9)
                .put("depth_enabled", depthEnabled).put("room_depth_frames", depthCount)
                .put("feature_points", points.size).put("feature_limit", MAX_FEATURES)
                .put("depth_points", room.vertices.size).put("depth_points_capped", room.full)
                .put("health_issues", JSONArray(warnings))
            if (depthCount > 0) info.put("room_depth_type", "f32")
            if (depthEnabled) {
                info.put("depth_unavailable", depthHistory.unavailable)
                    .put("depth_adjusted", depthHistory.adjusted)
                    .put("depth_max_adjustment_ns", depthHistory.maxAdjustmentNs)
                    .put("depth_unmatched", depthHistory.unmatched)
                    .put("depth_repeated_or_out_of_order", depthHistory.repeats)
                    .put("depth_delayed", delayedDepth)
            }
            camera?.let {
                info.put("width", it.width).put("height", it.height)
                    .put("first_t_host", firstNs / 1e9).put("last_t_host", lastNs / 1e9)
            }
            directory.resolve("info.json").writeText(info.toString(2) + "\n")
        }
        return warnings
    }

    companion object {
        private const val MAX_FEATURES = 100_000
    }
}
