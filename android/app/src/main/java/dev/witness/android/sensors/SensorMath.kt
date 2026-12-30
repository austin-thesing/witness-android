package dev.witness.android.sensors

import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sqrt

internal const val STANDARD_GRAVITY = 9.80665
internal const val STANDARD_PRESSURE_HPA = 1013.25
private const val BAROMETRIC_SCALE_HEIGHT_M = 44330.0
private const val BAROMETRIC_EXPONENT = 1.0 / 5.255

internal const val IMU_HEADER = "t,sensor,x,y,z"
internal const val ATTITUDE_HEADER =
    "t,qw,qx,qy,qz,gravity_x,gravity_y,gravity_z,user_x,user_y,user_z,rate_x,rate_y,rate_z"
internal const val HEIGHT_HEADER = "t,relative_m,pressure_kpa"

internal data class Vec3(val x: Double, val y: Double, val z: Double) {
    fun isFinite(): Boolean = x.isFinite() && y.isFinite() && z.isFinite()
}

internal data class Quat(val w: Double, val x: Double, val y: Double, val z: Double) {
    fun isFinite(): Boolean = w.isFinite() && x.isFinite() && y.isFinite() && z.isFinite()
}

internal val ZERO_VEC3 = Vec3(0.0, 0.0, 0.0)

private val POW10 = longArrayOf(
    1L,
    10L,
    100L,
    1_000L,
    10_000L,
    100_000L,
    1_000_000L,
    10_000_000L,
    100_000_000L,
)

internal fun cleanZero(value: Double): Double = if (value == 0.0) 0.0 else value

/**
 * Converts Android `TYPE_ACCELEROMETER` (m/s², +Z = +9.80665 when flat face-up)
 * to Witness / CoreMotion convention (G, +Z = -1.0 when flat face-up).
 */
internal fun accelMps2ToWitnessG(x: Float, y: Float, z: Float): Vec3? {
    val gx = cleanZero(-x.toDouble() / STANDARD_GRAVITY)
    val gy = cleanZero(-y.toDouble() / STANDARD_GRAVITY)
    val gz = cleanZero(-z.toDouble() / STANDARD_GRAVITY)
    val out = Vec3(gx, gy, gz)
    return if (out.isFinite()) out else null
}

/**
 * Converts Android `TYPE_LINEAR_ACCELERATION` (m/s²) to Witness / CoreMotion
 * `userAcceleration` convention (G), preserving `accel == gravity + user`.
 */
internal fun linearAccelMps2ToWitnessG(x: Float, y: Float, z: Float): Vec3? =
    accelMps2ToWitnessG(x, y, z)

/**
 * Converts Android `TYPE_GAME_ROTATION_VECTOR` or `TYPE_ROTATION_VECTOR` values
 * (`[qx, qy, qz]` or `[qx, qy, qz, qw, ...]`) into a unit phone-to-world quaternion
 * `(w, x, y, z)` with sign continuity relative to [previous].
 */
internal fun rotationVectorToQuaternion(values: FloatArray, previous: Quat? = null): Quat? {
    if (values.size < 3) return null
    val x = values[0].toDouble()
    val y = values[1].toDouble()
    val z = values[2].toDouble()
    if (!x.isFinite() || !y.isFinite() || !z.isFinite()) return null

    val w = if (values.size >= 4) {
        val rawW = values[3].toDouble()
        if (!rawW.isFinite()) return null
        rawW
    } else {
        val rem = 1.0 - (x * x + y * y + z * z)
        if (rem > 0.0) sqrt(rem) else 0.0
    }

    val norm = sqrt(w * w + x * x + y * y + z * z)
    if (!norm.isFinite() || norm <= 0.5) return null

    var qw = w / norm
    var qx = x / norm
    var qy = y / norm
    var qz = z / norm
    if (previous != null) {
        val dot = previous.w * qw + previous.x * qx + previous.y * qy + previous.z * qz
        if (dot < 0.0) {
            qw = -qw
            qx = -qx
            qy = -qy
            qz = -qz
        }
    }

    val out = Quat(cleanZero(qw), cleanZero(qx), cleanZero(qy), cleanZero(qz))
    return if (out.isFinite()) out else null
}

/**
 * Projects world downward gravity `(0, 0, -1)` G into device coordinates using unit
 * phone-to-world quaternion [q], matching CoreMotion `CMDeviceMotion.gravity`.
 */
internal fun gravityFromQuaternion(q: Quat): Vec3 {
    val gx = 2.0 * (q.w * q.y - q.x * q.z)
    val gy = -2.0 * (q.y * q.z + q.w * q.x)
    val gz = 2.0 * (q.x * q.x + q.y * q.y) - 1.0
    return Vec3(cleanZero(gx), cleanZero(gy), cleanZero(gz))
}

internal fun userAccelFromTotalAndGravity(accelG: Vec3, gravityG: Vec3): Vec3 = Vec3(
    cleanZero(accelG.x - gravityG.x),
    cleanZero(accelG.y - gravityG.y),
    cleanZero(accelG.z - gravityG.z),
)

internal fun pressureHpaToKpa(pressureHpa: Float): Double? {
    val p = pressureHpa.toDouble()
    if (!p.isFinite() || p <= 0.0) return null
    val kpa = p * 0.1
    return if (kpa.isFinite()) kpa else null
}

internal fun altitudeFromPressureHpa(pressureHpa: Double): Double? {
    if (!pressureHpa.isFinite() || pressureHpa <= 0.0) return null
    val alt = BAROMETRIC_SCALE_HEIGHT_M * (1.0 - (pressureHpa / STANDARD_PRESSURE_HPA).pow(BAROMETRIC_EXPONENT))
    return if (alt.isFinite()) alt else null
}

internal fun relativeAltitudeM(pressureHpa: Double, baselineAltitudeM: Double): Double? {
    if (!baselineAltitudeM.isFinite()) return null
    val alt = altitudeFromPressureHpa(pressureHpa) ?: return null
    val rel = alt - baselineAltitudeM
    return if (rel.isFinite()) cleanZero(rel) else null
}

internal fun appendTimestampSeconds(sb: StringBuilder, timestampNs: Long) {
    if (timestampNs < 0L) {
        appendFixed(sb, timestampNs * 1e-9, 6)
        return
    }
    var sec = timestampNs / 1_000_000_000L
    var micros = (timestampNs % 1_000_000_000L + 500L) / 1_000L
    if (micros >= 1_000_000L) {
        sec += 1L
        micros -= 1_000_000L
    }
    sb.append(sec).append('.')
    appendZeroPadded(sb, micros, 6)
}

internal fun appendFixed(sb: StringBuilder, value: Double, decimals: Int) {
    if (!value.isFinite()) {
        sb.append('0')
        return
    }
    val absVal = abs(value)
    if (decimals in 1..8) {
        val scale = POW10[decimals]
        val maxFast = 1_000_000_000_000_000.0 / scale
        if (absVal < maxFast) {
            val scaled = (absVal * scale).roundToLong()
            if (scaled == 0L) {
                sb.append("0.")
                for (i in 0 until decimals) sb.append('0')
                return
            }
            if (value < 0.0) sb.append('-')
            sb.append(scaled / scale).append('.')
            appendZeroPadded(sb, scaled % scale, decimals)
            return
        }
    }
    sb.append(String.format(Locale.US, "%.${decimals}f", value))
}

private fun appendZeroPadded(sb: StringBuilder, value: Long, width: Int) {
    var div = POW10[width - 1]
    while (div > 1L && value < div) {
        sb.append('0')
        div /= 10L
    }
    sb.append(value)
}

internal fun formatImuRow(
    sb: StringBuilder,
    timestampNs: Long,
    sensorCode: Char,
    x: Double,
    y: Double,
    z: Double,
    decimals: Int,
): String {
    sb.setLength(0)
    appendTimestampSeconds(sb, timestampNs)
    sb.append(',').append(sensorCode).append(',')
    appendFixed(sb, x, decimals)
    sb.append(',')
    appendFixed(sb, y, decimals)
    sb.append(',')
    appendFixed(sb, z, decimals)
    sb.append('\n')
    return sb.toString()
}

internal fun formatAttitudeRow(
    sb: StringBuilder,
    timestampNs: Long,
    q: Quat,
    gravity: Vec3,
    user: Vec3,
    rate: Vec3,
): String {
    sb.setLength(0)
    appendTimestampSeconds(sb, timestampNs)
    sb.append(',')
    appendFixed(sb, q.w, 8); sb.append(',')
    appendFixed(sb, q.x, 8); sb.append(',')
    appendFixed(sb, q.y, 8); sb.append(',')
    appendFixed(sb, q.z, 8); sb.append(',')
    appendFixed(sb, gravity.x, 6); sb.append(',')
    appendFixed(sb, gravity.y, 6); sb.append(',')
    appendFixed(sb, gravity.z, 6); sb.append(',')
    appendFixed(sb, user.x, 6); sb.append(',')
    appendFixed(sb, user.y, 6); sb.append(',')
    appendFixed(sb, user.z, 6); sb.append(',')
    appendFixed(sb, rate.x, 6); sb.append(',')
    appendFixed(sb, rate.y, 6); sb.append(',')
    appendFixed(sb, rate.z, 6)
    sb.append('\n')
    return sb.toString()
}

internal fun formatHeightRow(
    sb: StringBuilder,
    timestampNs: Long,
    relativeM: Double,
    pressureKpa: Double,
): String {
    sb.setLength(0)
    appendTimestampSeconds(sb, timestampNs)
    sb.append(',')
    appendFixed(sb, relativeM, 4)
    sb.append(',')
    appendFixed(sb, pressureKpa, 6)
    sb.append('\n')
    return sb.toString()
}

internal data class SensorHardwareSummary(
    val key: String,
    val available: Boolean,
    val registered: Boolean,
    val name: String? = null,
    val vendor: String? = null,
    val minDelayUs: Int? = null,
    val requestedPeriodUs: Int? = null,
    val samples: Long = 0L,
)

internal data class StreamSummary(
    val key: String,
    val file: String,
    val rows: Long,
    val firstTimestampNs: Long?,
    val lastTimestampNs: Long?,
    val counts: Map<String, Long>? = null,
    val baselinePressureKpa: Double? = null,
)

internal data class SensorsInfoSummary(
    val startElapsedNs: Long,
    val endElapsedNs: Long,
    val attitudeSource: String?,
    val userAccelSource: String?,
    val streams: List<StreamSummary>,
    val sensors: List<SensorHardwareSummary>,
    val healthIssues: List<String>,
)

internal fun encodeSensorsInfoJson(summary: SensorsInfoSummary): String {
    val sb = StringBuilder(1024)
    val durationNs = (summary.endElapsedNs - summary.startElapsedNs).coerceAtLeast(0L)
    sb.append("{\n")
    sb.append("  \"platform\": \"android\",\n")
    sb.append("  \"clock_domain\": \"elapsed_realtime_nanos\",\n")
    sb.append("  \"start_t_host\": "); appendTimestampSeconds(sb, summary.startElapsedNs); sb.append(",\n")
    sb.append("  \"end_t_host\": "); appendTimestampSeconds(sb, summary.endElapsedNs); sb.append(",\n")
    sb.append("  \"duration_s\": "); appendTimestampSeconds(sb, durationNs); sb.append(",\n")
    if (summary.attitudeSource != null) {
        sb.append("  \"attitude_source\": "); appendJsonString(sb, summary.attitudeSource); sb.append(",\n")
    }
    if (summary.userAccelSource != null) {
        sb.append("  \"user_accel_source\": "); appendJsonString(sb, summary.userAccelSource); sb.append(",\n")
    }

    sb.append("  \"streams\": {")
    if (summary.streams.isNotEmpty()) sb.append('\n')
    summary.streams.forEachIndexed { idx, stream ->
        sb.append("    "); appendJsonString(sb, stream.key); sb.append(": {\n")
        sb.append("      \"file\": "); appendJsonString(sb, stream.file); sb.append(",\n")
        sb.append("      \"rows\": ").append(stream.rows)
        if (stream.firstTimestampNs != null) {
            sb.append(",\n      \"first_t\": "); appendTimestampSeconds(sb, stream.firstTimestampNs)
        }
        if (stream.lastTimestampNs != null) {
            sb.append(",\n      \"last_t\": "); appendTimestampSeconds(sb, stream.lastTimestampNs)
        }
        if (!stream.counts.isNullOrEmpty()) {
            sb.append(",\n      \"counts\": {")
            var firstCount = true
            for ((k, v) in stream.counts) {
                if (!firstCount) sb.append(", ")
                firstCount = false
                appendJsonString(sb, k); sb.append(": ").append(v)
            }
            sb.append('}')
        }
        val baseline = stream.baselinePressureKpa
        if (baseline != null && baseline.isFinite()) {
            sb.append(",\n      \"baseline_pressure_kpa\": "); appendFixed(sb, baseline, 6)
        }
        sb.append("\n    }")
        if (idx < summary.streams.lastIndex) sb.append(',')
        sb.append('\n')
    }
    if (summary.streams.isNotEmpty()) sb.append("  ")
    sb.append("},\n")

    sb.append("  \"sensors\": {")
    if (summary.sensors.isNotEmpty()) sb.append('\n')
    summary.sensors.forEachIndexed { idx, s ->
        sb.append("    "); appendJsonString(sb, s.key); sb.append(": {\n")
        sb.append("      \"available\": ").append(s.available).append(",\n")
        sb.append("      \"registered\": ").append(s.registered)
        if (s.name != null) {
            sb.append(",\n      \"name\": "); appendJsonString(sb, s.name)
        }
        if (s.vendor != null) {
            sb.append(",\n      \"vendor\": "); appendJsonString(sb, s.vendor)
        }
        if (s.minDelayUs != null) {
            sb.append(",\n      \"min_delay_us\": ").append(s.minDelayUs)
        }
        if (s.requestedPeriodUs != null) {
            sb.append(",\n      \"requested_period_us\": ").append(s.requestedPeriodUs)
        }
        sb.append(",\n      \"samples\": ").append(s.samples)
        sb.append("\n    }")
        if (idx < summary.sensors.lastIndex) sb.append(',')
        sb.append('\n')
    }
    if (summary.sensors.isNotEmpty()) sb.append("  ")
    sb.append("},\n")

    sb.append("  \"health_issues\": [")
    summary.healthIssues.forEachIndexed { idx, issue ->
        if (idx > 0) sb.append(", ")
        appendJsonString(sb, issue)
    }
    sb.append("]\n}\n")
    return sb.toString()
}

private fun appendJsonString(sb: StringBuilder, value: String) {
    sb.append('"')
    for (ch in value) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (ch.code < 0x20) {
                sb.append(String.format(Locale.US, "\\u%04x", ch.code))
            } else {
                sb.append(ch)
            }
        }
    }
    sb.append('"')
}
