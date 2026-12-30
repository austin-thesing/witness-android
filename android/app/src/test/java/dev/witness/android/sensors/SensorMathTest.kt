package dev.witness.android.sensors

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class SensorMathTest {

    @Test
    fun csvHeadersMatchWitnessFormat21() {
        assertEquals("t,sensor,x,y,z", IMU_HEADER)
        assertEquals(5, IMU_HEADER.split(',').size)

        assertEquals(
            "t,qw,qx,qy,qz,gravity_x,gravity_y,gravity_z,user_x,user_y,user_z,rate_x,rate_y,rate_z",
            ATTITUDE_HEADER,
        )
        assertEquals(14, ATTITUDE_HEADER.split(',').size)

        assertEquals("t,relative_m,pressure_kpa", HEIGHT_HEADER)
        assertEquals(3, HEIGHT_HEADER.split(',').size)
    }

    @Test
    fun accelerometerAndLinearAccelerationMatchCoreMotionConvention() {
        // Flat face-up at rest: Android reports (0, 0, +9.80665) m/s² -> Witness/CoreMotion (0, 0, -1) G.
        val flat = accelMps2ToWitnessG(0f, 0f, STANDARD_GRAVITY.toFloat())
        assertNotNull(flat)
        assertEquals(0.0, flat!!.x, 1e-6)
        assertEquals(0.0, flat.y, 1e-6)
        assertEquals(-1.0, flat.z, 1e-6)

        // Upright portrait at rest: Android (0, +g, 0) -> Witness (0, -1, 0) G.
        val portrait = accelMps2ToWitnessG(0f, STANDARD_GRAVITY.toFloat(), 0f)!!
        assertEquals(0.0, portrait.x, 1e-6)
        assertEquals(-1.0, portrait.y, 1e-6)
        assertEquals(0.0, portrait.z, 1e-6)

        // Free-fall from face-up: Android accel=0, gravity=(0,0,+g), linear=(0,0,-g).
        // Witness preserves total == gravity + user: (0,0,0) == (0,0,-1) + (0,0,+1).
        val freeFallAccel = accelMps2ToWitnessG(0f, 0f, 0f)!!
        val freeFallLinear = linearAccelMps2ToWitnessG(0f, 0f, -STANDARD_GRAVITY.toFloat())!!
        val faceUpGravity = gravityFromQuaternion(Quat(1.0, 0.0, 0.0, 0.0))
        assertEquals(freeFallAccel.z, faceUpGravity.z + freeFallLinear.z, 1e-6)
        val fallbackUser = userAccelFromTotalAndGravity(freeFallAccel, faceUpGravity)
        assertEquals(freeFallLinear.x, fallbackUser.x, 1e-6)
        assertEquals(freeFallLinear.y, fallbackUser.y, 1e-6)
        assertEquals(freeFallLinear.z, fallbackUser.z, 1e-6)

        // Rejects non-finite samples.
        assertNull(accelMps2ToWitnessG(Float.NaN, 0f, 0f))
        assertNull(accelMps2ToWitnessG(0f, Float.POSITIVE_INFINITY, 0f))
    }

    @Test
    fun rotationVectorConversionNormalizesAndMaintainsHemisphereContinuity() {
        val halfSqrt2 = (sqrt(2.0) / 2.0).toFloat()

        // 3-element vector reconstructs scalar w.
        val q3 = rotationVectorToQuaternion(floatArrayOf(halfSqrt2, 0f, 0f))
        assertNotNull(q3)
        assertEquals(sqrt(2.0) / 2.0, q3!!.w, 1e-6)
        assertEquals(sqrt(2.0) / 2.0, q3.x, 1e-6)
        assertEquals(0.0, q3.y, 1e-6)
        assertEquals(0.0, q3.z, 1e-6)

        // 4-element slightly unnormalized vector is normalized.
        val q4 = rotationVectorToQuaternion(floatArrayOf(0f, 0f, 0f, 1.2f))!!
        assertEquals(1.0, q4.w, 1e-9)

        // Hemisphere continuity flips antipodal quaternion to stay continuous with previous.
        val antipodal = rotationVectorToQuaternion(floatArrayOf(-halfSqrt2, 0f, 0f, -halfSqrt2), previous = q3)!!
        assertTrue(antipodal.w > 0.0)
        assertTrue(antipodal.x > 0.0)

        // Rejects short, degenerate, and non-finite arrays.
        assertNull(rotationVectorToQuaternion(floatArrayOf(0f, 0f)))
        assertNull(rotationVectorToQuaternion(floatArrayOf(0f, 0f, 0f, 0f)))
        assertNull(rotationVectorToQuaternion(floatArrayOf(Float.NaN, 0f, 0f, 1f)))
    }

    @Test
    fun gravityFromQuaternionMatchesCardinalOrientationsAndIsYawInvariant() {
        val s = sqrt(2.0) / 2.0

        // Flat face-up -> (0, 0, -1)
        val faceUp = gravityFromQuaternion(Quat(1.0, 0.0, 0.0, 0.0))
        assertEquals(0.0, faceUp.x, 1e-9)
        assertEquals(0.0, faceUp.y, 1e-9)
        assertEquals(-1.0, faceUp.z, 1e-9)

        // Flat face-down (180 deg around X) -> (0, 0, +1)
        val faceDown = gravityFromQuaternion(Quat(0.0, 1.0, 0.0, 0.0))
        assertEquals(0.0, faceDown.x, 1e-9)
        assertEquals(0.0, faceDown.y, 1e-9)
        assertEquals(1.0, faceDown.z, 1e-9)

        // Upright portrait (+90 deg around X) -> (0, -1, 0)
        val portrait = gravityFromQuaternion(Quat(s, s, 0.0, 0.0))
        assertEquals(0.0, portrait.x, 1e-9)
        assertEquals(-1.0, portrait.y, 1e-9)
        assertEquals(0.0, portrait.z, 1e-9)

        // Landscape right (-90 deg around Y) -> (-1, 0, 0)
        val landscapeRight = gravityFromQuaternion(Quat(s, 0.0, -s, 0.0))
        assertEquals(-1.0, landscapeRight.x, 1e-9)
        assertEquals(0.0, landscapeRight.y, 1e-9)
        assertEquals(0.0, landscapeRight.z, 1e-9)

        // Arbitrary world-Z yaw applied to upright portrait leaves device-frame gravity unchanged.
        val yawRad = 1.2345
        val cy = cos(yawRad / 2.0)
        val sy = sin(yawRad / 2.0)
        // q = q_yaw(cy, 0, 0, sy) * q_portrait(s, s, 0, 0)
        val yawedPortrait = Quat(cy * s, cy * s, sy * s, sy * s)
        val gYawed = gravityFromQuaternion(yawedPortrait)
        assertEquals(0.0, gYawed.x, 1e-9)
        assertEquals(-1.0, gYawed.y, 1e-9)
        assertEquals(0.0, gYawed.z, 1e-9)
    }

    @Test
    fun barometricPressureAndRelativeAltitudeConversions() {
        assertEquals(101.325, pressureHpaToKpa(1013.25f)!!, 1e-5)
        assertNull(pressureHpaToKpa(0f))
        assertNull(pressureHpaToKpa(-10f))
        assertNull(pressureHpaToKpa(Float.NaN))

        val baseSea = altitudeFromPressureHpa(1013.25)!!
        assertEquals(0.0, baseSea, 1e-9)
        assertEquals(0.0, relativeAltitudeM(1013.25, baseSea)!!, 1e-9)

        // Pressure drop corresponds to climbing (~10 m per ~1.20 hPa at sea level).
        val climbed = relativeAltitudeM(1012.05, baseSea)!!
        assertTrue("Expected positive climb around 10m, got $climbed", climbed in 9.5..10.5)

        // Pressure rise corresponds to descending.
        val descended = relativeAltitudeM(1014.45, baseSea)!!
        assertTrue("Expected negative descent around -10m, got $descended", descended in -10.5..-9.5)
    }

    @Test
    fun csvFormattingIsLocaleIndependentAndExact() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val sb = StringBuilder()

            val imuRow = formatImuRow(sb, 1_234_567_890_600L, 'g', -0.0, 0.00045, -1.25, 6)
            assertEquals("1234.567891,g,0.000000,0.000450,-1.250000\n", imuRow)
            assertEquals(5, imuRow.trimEnd('\n').split(',').size)

            // Microsecond carry rollover.
            val rolloverRow = formatHeightRow(sb, 999_999_600L, -0.00001, 101.325)
            assertEquals("1.000000,0.0000,101.325000\n", rolloverRow)
            assertEquals(3, rolloverRow.trimEnd('\n').split(',').size)

            val attRow = formatAttitudeRow(
                sb,
                42_000_000_000L,
                Quat(1.0, 0.0, 0.0, 0.0),
                Vec3(0.0, 0.0, -1.0),
                Vec3(0.001, -0.002, 0.003),
                Vec3(0.1, -0.2, 0.3),
            )
            assertEquals(
                "42.000000,1.00000000,0.00000000,0.00000000,0.00000000,0.000000,0.000000,-1.000000,0.001000,-0.002000,0.003000,0.100000,-0.200000,0.300000\n",
                attRow,
            )
            assertEquals(14, attRow.trimEnd('\n').split(',').size)
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun sensorsInfoJsonIsValidAndEscapesStrings() {
        val summary = SensorsInfoSummary(
            startElapsedNs = 10_000_000_000L,
            endElapsedNs = 15_500_000_000L,
            attitudeSource = "game_rotation_vector",
            userAccelSource = "linear_acceleration",
            streams = listOf(
                StreamSummary(
                    key = "imu",
                    file = "imu.csv",
                    rows = 1100,
                    firstTimestampNs = 10_005_000_000L,
                    lastTimestampNs = 15_495_000_000L,
                    counts = linkedMapOf("g" to 500L, "a" to 500L, "m" to 100L),
                ),
                StreamSummary(
                    key = "height",
                    file = "height.csv",
                    rows = 50,
                    firstTimestampNs = 10_100_000_000L,
                    lastTimestampNs = 15_400_000_000L,
                    baselinePressureKpa = 101.325,
                ),
            ),
            sensors = listOf(
                SensorHardwareSummary(
                    key = "gyroscope",
                    available = true,
                    registered = true,
                    name = "BMI260 \"Gyro\"\nRev\\1",
                    vendor = "Bosch",
                    minDelayUs = 2500,
                    requestedPeriodUs = 5000,
                    samples = 500,
                ),
                SensorHardwareSummary(
                    key = "pressure",
                    available = false,
                    registered = false,
                ),
            ),
            healthIssues = listOf("Quote \"test\" issue"),
        )

        val jsonText = encodeSensorsInfoJson(summary)
        assertTrue(jsonText.endsWith("\n"))

        val root = JSONObject(jsonText)
        assertEquals("android", root.getString("platform"))
        assertEquals("elapsed_realtime_nanos", root.getString("clock_domain"))
        assertEquals(5.5, root.getDouble("duration_s"), 1e-6)
        assertEquals("game_rotation_vector", root.getString("attitude_source"))
        assertEquals(1100L, root.getJSONObject("streams").getJSONObject("imu").getLong("rows"))
        assertEquals(
            "BMI260 \"Gyro\"\nRev\\1",
            root.getJSONObject("sensors").getJSONObject("gyroscope").getString("name"),
        )
        assertFalse(root.getJSONObject("sensors").getJSONObject("pressure").has("name"))
        assertEquals("Quote \"test\" issue", root.getJSONArray("health_issues").getString(0))
    }
}
