package dev.witness.android.frames

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics as Camera
import android.hardware.camera2.CaptureResult as Result
import android.os.Build
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject

internal const val NS_PER_SECOND = 1_000_000_000.0

private fun Rect.viewport() = Viewport(
    left.toDouble(), top.toDouble(), width().toDouble(), height().toDouble(),
)

private fun Float?.positive() = this?.takeIf { it.isFinite() && it > 0 }?.toDouble()
private fun Boolean?.flag() = this?.let { if (it) 1 else 0 }

private fun FloatArray?.calibration(): Intrinsics? {
    if (this == null || size < 4 || take(4).any { !it.isFinite() } || this[0] <= 0 || this[1] <= 0) return null
    return Intrinsics(this[0].toDouble(), this[1].toDouble(), this[2].toDouble(), this[3].toDouble())
}

/** Only the first frame's summary is retained. The CSVs preserve per-frame changes. */
internal class CameraMetadata(
    camera: Camera,
    private val size: Size,
    oneXFocalMm: Float?,
) {
    private val active = camera[Camera.SENSOR_INFO_ACTIVE_ARRAY_SIZE]
    private val raw = camera[Camera.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE] ?: active
    private val physical = camera[Camera.SENSOR_INFO_PHYSICAL_SIZE]
    private val factory = camera[Camera.LENS_INTRINSIC_CALIBRATION].calibration()
    private val focalLengths = camera[Camera.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]
    private val primaryMm = oneXFocalMm.positive() ?: focalLengths?.singleOrNull().positive()
    private val maxDiopters = camera[Camera.LENS_INFO_MINIMUM_FOCUS_DISTANCE].positive()
    private val focusSource = when (camera[Camera.LENS_INFO_FOCUS_DISTANCE_CALIBRATION]) {
        Camera.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "camera2_calibrated"
        Camera.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "camera2_approximate"
        else -> null
    }
    private val evStep = camera[Camera.CONTROL_AE_COMPENSATION_STEP]?.toDouble()?.takeIf { it.isFinite() }
    val summary = JSONObject()
    val lens = JSONObject()

    fun row(result: Result, sensorNs: Long, callbackNs: Long): FrameRow {
        val zoom = if (Build.VERSION.SDK_INT >= 30) result[Result.CONTROL_ZOOM_RATIO].positive() ?: 1.0 else 1.0
        val physicalId = if (Build.VERSION.SDK_INT >= 29) result[Result.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID] else null
        val focal = result[Result.LENS_FOCAL_LENGTH].positive()
        val uncorrected = Build.VERSION.SDK_INT >= 28 && result[Result.DISTORTION_CORRECTION_MODE] == Result.DISTORTION_CORRECTION_MODE_OFF
        val array = (if (uncorrected) raw else active)?.takeUnless { it.isEmpty }
        val crop = result[Result.SCALER_CROP_REGION]?.takeUnless { it.isEmpty }?.viewport()
            ?: array?.let { Viewport(0.0, 0.0, it.width().toDouble(), it.height().toDouble()) }
        val view = crop?.fit(size.width, size.height)
        // Zoom ratio already includes optical lens switching. Use the logical 1×
        // reference at non-unit zoom, never telephoto focal length × total zoom.
        val calibration = (if (zoom == 1.0) result[Result.LENS_INTRINSIC_CALIBRATION].calibration() else null)
            ?: factory
        val baseMm = if (zoom == 1.0) focal ?: primaryMm else primaryMm
        val source = when {
            calibration != null -> "camera2_intrinsic_calibration"
            else -> "physical_size_and_focal_length"
        }
        val k = if (array == null || view == null) null else {
            val base = if (calibration != null && raw != null) {
                calibration.copy(cx = calibration.cx + raw.left - array.left, cy = calibration.cy + raw.top - array.top)
            } else if (baseMm != null && physical != null && physical.width > 0 && physical.height > 0) {
                Intrinsics(
                    baseMm * array.width() / physical.width, baseMm * array.height() / physical.height,
                    array.width() / 2.0, array.height() / 2.0,
                )
            } else null
            base?.let { view.project(it, array.viewport(), zoom, size.width) }
        }

        val exposure = result[Result.SENSOR_EXPOSURE_TIME]?.let { it / NS_PER_SECOND }
        val iso = result[Result.SENSOR_SENSITIVITY]
        val aperture = result[Result.LENS_APERTURE].positive()
        val focus = result[Result.LENS_FOCUS_DISTANCE]?.takeIf { it.isFinite() && it >= 0 }
        // Witness uses 0 for closest focus and 1 for infinity.
        val position = if (focus != null && maxDiopters != null) (1 - focus / maxDiopters).coerceIn(0.0, 1.0) else null
        val metres = if (focus != null && focus > 0 && focusSource != null) 1.0 / focus else null
        val wb = result[Result.COLOR_CORRECTION_GAINS]
        val red = wb?.red.positive()
        val green = wb?.let { (it.greenEven.positive() ?: return@let null) / 2 + (it.greenOdd.positive() ?: return@let null) / 2 }
        val blue = wb?.blue.positive()
        val ev = evStep?.let { result[Result.CONTROL_AE_EXPOSURE_COMPENSATION]?.times(it) }
        val stabilization = result[Result.CONTROL_VIDEO_STABILIZATION_MODE]
        val ae = result[Result.CONTROL_AE_LOCK]
        val awb = result[Result.CONTROL_AWB_LOCK]
        val af = result[Result.CONTROL_AF_STATE]?.let {
            it == Result.CONTROL_AF_STATE_FOCUSED_LOCKED || it == Result.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
        }
        val readout = result[Result.SENSOR_ROLLING_SHUTTER_SKEW]?.let {
            if (view == null || array == null) null else it / NS_PER_SECOND * view.height / array.height()
        }
        val axis = if (readout != null) "top_to_bottom" else null
        val sign = if (readout != null) 1 else null
        if (summary.length() == 0) {
            summary.put("exposure", exposure).put("iso", iso).put("fstop", aperture)
                .put("lens_position", position).put("focal_length_mm", focal)
                .put("active_physical_id", physicalId).put("zoom_ratio", zoom)
                .put("active_stabilization", stabilization).put("ae_locked", ae)
                .put("awb_locked", awb).put("af_locked", af)
                .put("readout_s", readout).put("readout_axis", axis).put("readout_sign", sign)
            if (readout != null) summary.put("readout_source", "camera2_skew_estimate")
            if (red != null && green != null && blue != null) summary.put("wb_gains", JSONArray(listOf(red, green, blue)))
            lens.put("reference", JSONArray(listOf(size.width, size.height)))
                .put("source", if (k != null) source else "unavailable")
                .put("estimated", true).put("zoom_ratio", zoom)
                .put("fx", k?.fx).put("fy", k?.fy).put("cx", k?.cx).put("cy", k?.cy)
                .put("readout_s", readout).put("readout_axis", axis).put("readout_sign", sign)
        }
        val legacy = csv(exposure, iso, position, k?.fx, k?.fy, k?.cx, k?.cy, iso, red, green, blue)
        val detail = csv(
            callbackNs / NS_PER_SECOND, exposure, iso, aperture, position, metres,
            if (metres != null) focusSource else null, red, green, blue, null, null, ev,
            k?.fx, k?.fy, k?.cx, k?.cy, stabilization, ae.flag(), awb.flag(), af.flag(),
            null, readout, axis, sign,
        )
        return FrameRow(sensorNs, legacy, detail, csv(physicalId, focal, zoom))
    }
}

internal fun csv(vararg fields: Any?): String = fields.joinToString(",") {
    when (it) {
        null -> ""
        is Double -> if (it.isFinite()) it.toString() else ""
        is String -> it.replace(',', ';').replace('|', ';').replace('\n', ' ').replace('\r', ' ')
        else -> it.toString()
    }
}
