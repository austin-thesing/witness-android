package dev.witness.android.scan

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/** Camera2 REALTIME shares the sensor clock. For other cameras preserve the
 * AR frame intervals, anchored to the first observed frame's arrival. */
internal class ScanClock(private val realtime: Boolean?) {
    var estimatedOffset: Long? = null
        private set

    fun toHost(frameNs: Long, cameraNs: Long, arrivalNs: Long): Long {
        if (realtime == true && cameraNs > 0 && estimatedOffset == null) return cameraNs
        val offset = estimatedOffset ?: (arrivalNs - frameNs).also { estimatedOffset = it }
        return frameNs + offset
    }
}

internal data class Lens(
    val width: Int, val height: Int, val fx: Float, val fy: Float, val cx: Float, val cy: Float
) {
    fun scaledTo(w: Int, h: Int): Lens {
        val sx = w.toFloat() / width
        val sy = h.toFloat() / height
        return Lens(w, h, fx * sx, fy * sy, cx * sx, cy * sy)
    }
}

/** A snapshot of a tracked frame. ARCore Camera and CameraIntrinsics objects are
 * updated in-place, so keep only copied values after session.update(). */
internal class DepthPose(
    val frameNs: Long,
    val cameraNs: Long,
    val timeNs: Long,
    val pose: FloatArray,
    val texture: Lens
)

internal class AlignedDepth(val source: DepthPose, val map: DepthMap)

/** Owned by the renderer for a single recording. On Pixel, the depth timestamp
 * can differ slightly from the AR frame and by much more from Camera2.
 * Associate only a single candidate in a window narrower than half a frame. */
internal class DepthHistory {
    private val poses = ArrayDeque<DepthPose>()
    private var lastAcceptedNs = Long.MIN_VALUE
    private var lastImageNs = Long.MIN_VALUE
    private var maxSkewNs = 12_000_000L
    var adjusted = 0
        private set
    var maxAdjustmentNs = 0L
        private set
    var unmatched = 0
        private set
    var repeats = 0
        private set
    var unavailable = 0
        private set

    fun unavailable() { unavailable++ }

    fun remember(current: DepthPose) {
        poses.peekLast()?.let { previous ->
            val period = current.frameNs - previous.frameNs
            if (period > 0) maxSkewNs = minOf(maxSkewNs, period * 2 / 5)
        }
        while (poses.isNotEmpty() && (current.timeNs - poses.first.timeNs > 1_000_000_000L || poses.size >= 120)) {
            poses.removeFirst()
        }
        poses.addLast(current)
    }

    fun rejected(timeNs: Long) {
        // A saturated writer did not accept this path row.
        if (poses.peekLast()?.timeNs == timeNs) poses.removeLast()
    }

    fun match(imageNs: Long): DepthPose? {
        if (imageNs > 0 && imageNs == lastImageNs) {
            repeats++
            return null
        }
        val exact = poses.filter { imageNs > 0 && (it.frameNs == imageNs || it.cameraNs == imageNs) }
        // AR frames at 30 fps are about 33 ms apart. Do not extend the
        // tolerance to the camera sensor clock, which can be shifted by 22 ms.
        val source = when {
            exact.isNotEmpty() -> exact.singleOrNull()
            imageNs <= 0 -> null
            else -> poses.singleOrNull { it.frameNs > 0 && imageNs - it.frameNs in -maxSkewNs..maxSkewNs }
        }
        if (source == null) {
            unmatched++
            return null
        }
        // The same depth image may be returned on multiple updates. Compare
        // mapped times so either timestamp alias deduplicates the same pose.
        if (source.timeNs <= lastAcceptedNs) {
            repeats++
            return null
        }
        lastAcceptedNs = source.timeNs
        lastImageNs = imageNs
        if (exact.isEmpty()) {
            adjusted++
            maxAdjustmentNs = maxOf(maxAdjustmentNs, kotlin.math.abs(source.frameNs - imageNs))
        }
        return source
    }
}

internal data class ScanSample(
    val timeNs: Long,
    val pose: FloatArray,
    val camera: Lens,
    val exposureNs: Long?,
    val iso: Int?,
    val depth: AlignedDepth?,
    val features: Features?
) {
    // Pose.toMatrix already uses Witness's column-major camera-to-world convention.
    fun pathLine(index: Int) = buildString {
        append(index).append(',').append(timeNs / 1e9)
        for (v in pose) append(',').append(v)
        with(camera) {
            append(',').append(fx).append(',').append(fy)
            append(',').append(cx).append(',').append(cy)
        }
        // Tracking is normal (2). ARCore does not report EV, lumens or Kelvin.
        append(',').append(exposureNs?.div(1e9) ?: 0.0).append(",0,2,0,0,").append(iso ?: 0)
        append('\n')
    }

    companion object {
        const val HEADER = "frame,t,m00,m10,m20,m30,m01,m11,m21,m31,m02,m12,m22,m32," +
            "m03,m13,m23,m33,fx,fy,cx,cy,exposure,exposure_offset,tracking,light_lumen,light_kelvin,iso\n"
    }
}

internal class Features(val ids: IntArray, val points: FloatArray)

internal class DepthMap(val lens: Lens, private val depthMm: ShortArray) {
    fun metres(x: Int, y: Int) = (depthMm[y * lens.width + x].toInt() and 0xffff) / 1000f

    /** A single LZFSE uncompressed block and end-of-stream marker, independently
     * decodable by Apple's Compression framework, including the 12 framing bytes. */
    fun lzfse(): ByteArray {
        val payload = depthMm.size * Float.SIZE_BYTES
        val bytes = ByteBuffer.allocate(payload + 12).order(ByteOrder.LITTLE_ENDIAN)
        bytes.putInt(0x2d787662).putInt(payload) // bvx-
        for (mm in depthMm) bytes.putFloat((mm.toInt() and 0xffff) / 1000f)
        bytes.putInt(0x24787662) // bvx$
        return bytes.array()
    }

    companion object {
        /** Copy while the Android Image is live. The last row may omit its padding. */
        fun copy(lens: Lens, data: ByteBuffer, rowStride: Int, pixelStride: Int): DepthMap {
            val source = data.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val samples = ShortArray(lens.width * lens.height)
            var dest = 0
            for (y in 0 until lens.height) {
                val start = source.position() + y * rowStride
                for (x in 0 until lens.width) samples[dest++] = source.getShort(start + x * pixelStride)
            }
            return DepthMap(lens, samples)
        }
    }
}

/** A preview for 3D tools, separate from the lossless depth stream and AR
 * feature points. Limit coverage to 4 cm cells and cap memory on long scans. */
internal class RoomPoints {
    private val cells = HashMap<Long, FloatArray>()
    val vertices: Collection<FloatArray> get() = cells.values
    val full get() = cells.size >= 120_000

    fun add(depth: DepthMap, pose: FloatArray) {
        val k = depth.lens
        if (full || k.fx <= 0 || k.fy <= 0) return
        val stride = maxOf(1, k.width / 100)
        for (v in 0 until k.height step stride) {
            for (u in 0 until k.width step stride) {
                val d = depth.metres(u, v)
                // Reject unknown depth (zero) and distant or near-field noise.
                if (d !in 0.3f..15f) continue
                // D_16 stores axial depth. Convert image down and forward to
                // OpenGL +Y up and -Z forward before applying the tracked pose.
                val x = (u - k.cx) * d / k.fx
                val y = (k.cy - v) * d / k.fy
                val wx = pose[0] * x + pose[4] * y - pose[8] * d + pose[12]
                val wy = pose[1] * x + pose[5] * y - pose[9] * d + pose[13]
                val wz = pose[2] * x + pose[6] * y - pose[10] * d + pose[14]
                if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite()) continue
                val key = (cell(wx) shl 42) or (cell(wy) shl 21) or cell(wz)
                cells.getOrPut(key) { floatArrayOf(wx, wy, wz) }
                if (full) return
            }
        }
    }

    private fun cell(value: Float) = kotlin.math.floor(value / 0.04f).toLong() and 0x1fffffL
}
