package dev.witness.android.frames

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class Intrinsics(val fx: Double, val fy: Double, val cx: Double, val cy: Double)

/** Coordinates relative to the active array, before the encoder's aspect-ratio crop. */
internal data class Viewport(
    val left: Double,
    val top: Double,
    val width: Double,
    val height: Double,
) {
    fun fit(outputWidth: Int, outputHeight: Int): Viewport {
        val w = minOf(width, height * outputWidth / outputHeight)
        val h = minOf(height, width * outputHeight / outputWidth)
        return Viewport(left + (width - w) / 2, top + (height - h) / 2, w, h)
    }

    /**
     * Camera2 reports cropRegion in post-zoom coordinates. Zoom the 1× logical
     * calibration about the array centre first, then map the remaining crop.
     */
    fun project(k: Intrinsics, array: Viewport, zoom: Double, outputWidth: Int): Intrinsics {
        val scale = outputWidth / width
        val x = array.width / 2
        val y = array.height / 2
        return Intrinsics(
            k.fx * zoom * scale, k.fy * zoom * scale,
            (x + (k.cx - x) * zoom - left) * scale,
            (y + (k.cy - y) * zoom - top) * scale,
        )
    }
}

internal fun missingSlots(deltaUs: Long, fps: Int): Int {
    val slots = deltaUs * fps.toDouble() / 1_000_000
    return if (slots > 1.5) slots.roundToInt() - 1 else 0
}

/** A bounded reorder buffer for AVC/HEVC encoders emitting B frames in decode order. */
internal fun Sequence<Long>.presentationOrder(): Sequence<Long> = sequence {
    val window = PriorityQueue<Long>()
    for (pts in this@presentationOrder) {
        window.add(pts)
        if (window.size > 16) yield(window.remove())
    }
    while (window.isNotEmpty()) yield(window.remove())
}

internal data class FrameRow(
    val sensorNs: Long, val legacy: String, val detail: String, val optics: String,
    // ARCore can remap its frame time to the host clock. Keep the original
    // Android timestamp separate from the timestamp sent to the encoder.
    val rawSensorNs: Long? = sensorNs,
)

/** Consume each callback at most once. An encoder gap must not shift every later row. */
internal class FrameMatcher(
    private val rows: Iterator<FrameRow>, fps: Int,
    private val toleranceNs: Long = 500_000_000L / fps,
) {
    private var next = advance()
    val originNs = next?.sensorNs

    private fun advance() = if (rows.hasNext()) rows.next() else null

    /** Explicitly timestamped encoder input can report real omissions at both ends. */
    fun discardBefore(targetNs: Long, omitted: (FrameRow) -> Unit) {
        while (true) {
            val row = next ?: return
            if (row.sensorNs >= targetNs - toleranceNs) return
            omitted(row)
            next = advance()
        }
    }

    fun match(targetNs: Long): FrameRow? {
        var best: FrameRow? = null
        while (true) {
            val row = next ?: break
            if (row.sensorNs > targetNs + toleranceNs) break
            val distance = abs(row.sensorNs - targetNs)
            if (best != null && distance >= abs(best.sensorNs - targetNs)) break
            if (distance <= toleranceNs) best = row
            next = advance()
        }
        return best
    }
}
