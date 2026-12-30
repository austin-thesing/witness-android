package dev.witness.android.frames

import java.io.BufferedWriter
import java.io.File

internal data class FrameStats(
    val written: Int,
    val missed: Int,
    val drops: Int,
    val firstHost: Double,
    val lastHost: Double,
    val durationUs: Long,
)

/** The video track defines row order and count, even if capture metadata is missing. */
internal class FrameTables(
    private val take: File,
    private val role: String,
    private val fps: Int,
    private val variableRate: Boolean = false,
) {
    fun write(
        matcher: FrameMatcher,
        times: Iterator<Long>,
        shiftNs: Long,
        startNs: Long,
        color: String,
        range: String,
        encodedHostNs: Iterator<Long>? = null,
    ): FrameStats = withTables { frames, detail, gaps, optics ->
        val originNs = matcher.originNs ?: startNs
        val firstUs = times.next()
        var ptsUs = firstUs
        var lastUs = firstUs
        val periodUs = 1_000_000L / fps
        var written = 0
        var missed = 0
        var drops = 0
        var host = (originNs + shiftNs) / NS_PER_SECOND
        var firstHost = host
        fun omitted(row: FrameRow) {
            gaps.appendLine(csv(role, row.sensorNs / NS_PER_SECOND, null, written + drops,
                "encoder_gap", "no_sample", "submitted frame absent from video", 1))
            drops++
        }
        while (true) {
            val nextUs = if (times.hasNext()) times.next() else null
            // With variable AE frame rates, a longer exposure can be a valid sample interval.
            val gap = if (variableRate) 0 else missingSlots(ptsUs - lastUs, fps)
            if (gap > 0) {
                gaps.appendLine(csv(role, host + 1.0 / fps, ptsUs / 1e6, written + drops,
                    "pts_gap", "pts_gap", "nominal ${fps} fps", gap))
                drops += gap
            }
            // For EGL we know exactly when each sample was submitted. Avoid
            // re-anchoring a trimmed video to the first camera callback.
            val target = encodedHostNs?.next() ?: (originNs + (ptsUs - firstUs) * 1000)
            if (encodedHostNs != null) matcher.discardBefore(target, ::omitted)
            val row = matcher.match(target)
            if (row == null) missed++
            host = ((row?.sensorNs ?: target) + shiftNs) / NS_PER_SECOND
            if (written == 0) firstHost = host
            val durationUs = if (nextUs == null) periodUs else nextUs - ptsUs
            val prefix = csv(role, written, written + drops, host, ptsUs / 1e6, ptsUs, 1_000_000, durationUs / 1e6)
            frames.appendLine("$role,$written,$host,${row?.legacy ?: EMPTY_LEGACY}")
            detail.appendLine("$prefix,${row?.detail ?: EMPTY_DETAIL},$color,$range,")
            optics.appendLine("$written,${row?.rawSensorNs ?: ""},${row?.optics ?: ",,"}")
            written++
            lastUs = ptsUs
            ptsUs = nextUs ?: break
        }
        if (encodedHostNs != null) {
            check(!encodedHostNs.hasNext()) { "More encoder times than MP4 samples" }
            matcher.discardBefore(Long.MAX_VALUE, ::omitted)
        }
        FrameStats(written, missed, drops, firstHost, host, lastUs - firstUs + periodUs)
    }

    private inline fun withTables(
        write: (BufferedWriter, BufferedWriter, BufferedWriter, BufferedWriter) -> FrameStats,
    ): FrameStats = table("frames", FRAME_HEADER) { frames ->
        table("frames_v2", DETAIL_HEADER) { detail ->
            table("drops", DROP_HEADER) { gaps ->
                table("android_camera", OPTICS_HEADER) { optics ->
                    write(frames, detail, gaps, optics)
                }
            }
        }
    }

    private inline fun table(name: String, header: String, write: (BufferedWriter) -> FrameStats): FrameStats =
        File(take, "$name.csv").bufferedWriter().use { out ->
            out.appendLine(header)
            write(out)
        }
}

internal const val FRAME_HEADER = "camera,frame,t,exposure,iso,lens,fx,fy,cx,cy,iso_exact,wb_red,wb_green,wb_blue"
internal const val DETAIL_HEADER = "camera,written_frame,seq,t_host,t_raw_pts,pts_value,pts_timescale,duration_s,t_callback_host,exposure_s,iso_exact,aperture,lens_pos,focus_dist_m,focus_dist_src,wb_r,wb_g,wb_b,cct_k,tint,ev_offset,fx,fy,cx,cy,stab_mode,ae_locked,awb_locked,af_locked,exp_shifted,readout_s,readout_axis,readout_sign,color_space,range,timecode"
internal const val DROP_HEADER = "stream,t_host,t_raw_pts,expected_seq,kind,reason,reason_info,gap_frames"
internal const val OPTICS_HEADER = "written_frame,sensor_timestamp_ns,active_physical_id,focal_length_mm,zoom_ratio"
internal val EMPTY_LEGACY = ",".repeat(10)
internal val EMPTY_DETAIL = ",".repeat(24)
