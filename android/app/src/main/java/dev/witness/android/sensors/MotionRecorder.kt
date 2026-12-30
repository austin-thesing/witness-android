package dev.witness.android.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import kotlin.math.abs

/**
 * Records Android hardware motion and barometric pressure streams into a `.witness` bundle:
 * - `imu.csv` (`t,sensor,x,y,z` — gyro rad/s, accel G, mag µT)
 * - `attitude.csv` (`t,qw,qx,qy,qz,gravity_x..z,user_x..z,rate_x..z`)
 * - `height.csv` (`t,relative_m,pressure_kpa`)
 * - `sensors/info.json` (recording and hardware summary)
 *
 * All timestamps are seconds on `SystemClock.elapsedRealtimeNanos` (`SensorEvent.timestamp`).
 */
class MotionRecorder(context: Context) {
    private val appContext: Context = context.applicationContext ?: context
    private val lifecycleLock = Any()
    private var activeSession: RecordingSession? = null

    fun start(directory: File) {
        synchronized(lifecycleLock) {
            activeSession?.stop()
            activeSession = null

            val session = RecordingSession(appContext, directory)
            session.begin()
            activeSession = session
        }
    }

    fun stop(): List<String> {
        synchronized(lifecycleLock) {
            val current = activeSession ?: return emptyList()
            activeSession = null
            return current.stop()
        }
    }

    private class SensorSlot(
        val key: String,
        val label: String,
    ) {
        var sensor: Sensor? = null
        var registered: Boolean = false
        var requestedPeriodUs: Int? = null
        var sampleCount: Long = 0L
        var lastTimestampNs: Long = Long.MIN_VALUE

        fun toSummary(): SensorHardwareSummary = SensorHardwareSummary(
            key = key,
            available = sensor != null,
            registered = registered,
            name = sensor?.name?.takeIf { it.isNotBlank() },
            vendor = sensor?.vendor?.takeIf { it.isNotBlank() },
            minDelayUs = sensor?.minDelay,
            requestedPeriodUs = requestedPeriodUs,
            samples = sampleCount,
        )
    }

    private class CsvStreamWriter(
        private val file: File,
        private val header: String,
        private val onError: (String) -> Unit,
    ) {
        private var fos: FileOutputStream? = null
        private var writer: BufferedWriter? = null
        private var lastFlushNs: Long = 0L
        private var failed: Boolean = false
        private var closed: Boolean = false

        var rowCount: Long = 0L
            private set
        var firstTimestampNs: Long = Long.MIN_VALUE
            private set
        var lastTimestampNs: Long = Long.MIN_VALUE
            private set

        fun writeRow(row: String, timestampNs: Long, nowElapsedNs: Long): Boolean {
            if (failed || closed) return false
            return try {
                val out = writer ?: open(nowElapsedNs)
                out.write(row)
                rowCount += 1L
                if (firstTimestampNs == Long.MIN_VALUE || timestampNs < firstTimestampNs) {
                    firstTimestampNs = timestampNs
                }
                if (lastTimestampNs == Long.MIN_VALUE || timestampNs > lastTimestampNs) {
                    lastTimestampNs = timestampNs
                }
                if (nowElapsedNs - lastFlushNs >= PERIODIC_FLUSH_INTERVAL_NS) {
                    out.flush()
                    lastFlushNs = nowElapsedNs
                }
                true
            } catch (e: IOException) {
                handleFailure("Failed to write ${file.name}", e)
                false
            } catch (e: SecurityException) {
                handleFailure("Permission denied writing ${file.name}", e)
                false
            } catch (e: RuntimeException) {
                handleFailure("Unexpected error writing ${file.name}", e)
                false
            }
        }

        private fun open(nowElapsedNs: Long): BufferedWriter {
            file.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                    throw IOException("Cannot create parent directory ${parent.path}")
                }
            }
            val stream = FileOutputStream(file, false)
            val buffered = BufferedWriter(
                OutputStreamWriter(stream, StandardCharsets.UTF_8),
                WRITE_BUFFER_BYTES,
            )
            buffered.write(header)
            buffered.append('\n')
            fos = stream
            writer = buffered
            lastFlushNs = nowElapsedNs
            return buffered
        }

        fun closeAndSync() {
            if (closed) return
            closed = true
            val out = writer
            val stream = fos
            writer = null
            fos = null
            if (out == null) return
            try {
                out.flush()
                stream?.fd?.sync()
            } catch (e: IOException) {
                onError("Failed to flush ${file.name}: ${e.message ?: e::class.java.simpleName}")
            } finally {
                try {
                    out.close()
                } catch (e: IOException) {
                    onError("Failed to close ${file.name}: ${e.message ?: e::class.java.simpleName}")
                }
            }
        }

        private fun handleFailure(prefix: String, error: Throwable) {
            failed = true
            onError("$prefix: ${error.message ?: error::class.java.simpleName}")
            closeQuietly()
        }

        private fun closeQuietly() {
            val out = writer
            writer = null
            fos = null
            if (out != null) {
                try {
                    out.close()
                } catch (_: IOException) {
                    // Best-effort cleanup after an earlier write failure.
                }
            }
        }
    }

    private class RecordingSession(
        private val context: Context,
        private val directory: File,
    ) {
        private val startElapsedNs: Long = SystemClock.elapsedRealtimeNanos()
        private var endElapsedNs: Long = startElapsedNs
        private var directoryReady: Boolean = false

        private val issuesLock = Any()
        private val issues = LinkedHashSet<String>()

        private val gyroSlot = SensorSlot("gyroscope", "gyroscope")
        private val accelSlot = SensorSlot("accelerometer", "accelerometer")
        private val magSlot = SensorSlot("magnetometer", "magnetometer")
        private val attitudeSlot = SensorSlot("attitude", "attitude")
        private val linearSlot = SensorSlot("linear_acceleration", "linear acceleration")
        private val pressureSlot = SensorSlot("pressure", "barometer")

        private var attitudeSource: String? = null
        private var sensorManager: SensorManager? = null
        private var handlerThread: HandlerThread? = null
        private var handler: Handler? = null
        private var anyRegistered: Boolean = false

        @Volatile
        private var accepting: Boolean = true

        @Volatile
        private var closedOnSensorThread: Boolean = false
        private val closeLock = Any()

        // Accessed exclusively on handlerThread while recording, then read after thread.join().
        private val rowBuffer = StringBuilder(256)
        private val imuWriter = CsvStreamWriter(File(directory, "imu.csv"), IMU_HEADER, ::addIssue)
        private val attitudeWriter = CsvStreamWriter(File(directory, "attitude.csv"), ATTITUDE_HEADER, ::addIssue)
        private val heightWriter = CsvStreamWriter(File(directory, "height.csv"), HEIGHT_HEADER, ::addIssue)

        private var latestGyroNs: Long = Long.MIN_VALUE
        private var latestGyroX: Double = 0.0
        private var latestGyroY: Double = 0.0
        private var latestGyroZ: Double = 0.0

        private var latestAccelNs: Long = Long.MIN_VALUE
        private var latestAccelX: Double = 0.0
        private var latestAccelY: Double = 0.0
        private var latestAccelZ: Double = 0.0

        private var latestLinearNs: Long = Long.MIN_VALUE
        private var latestLinearX: Double = 0.0
        private var latestLinearY: Double = 0.0
        private var latestLinearZ: Double = 0.0

        private var prevQuat: Quat? = null
        private var baselineAltitudeM: Double = Double.NaN
        private var baselinePressureKpa: Double = Double.NaN
        private var usedLinearAccel: Boolean = false
        private var usedAccelFallback: Boolean = false

        private val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (!accepting || closedOnSensorThread) return
                try {
                    handleEvent(event)
                } catch (e: RuntimeException) {
                    addIssue("Sensor callback error: ${e.message ?: e::class.java.simpleName}")
                }
            }

            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
        }

        fun begin() {
            var dirError: String? = null
            directoryReady = try {
                (directory.exists() || directory.mkdirs()) && directory.isDirectory
            } catch (e: SecurityException) {
                dirError = "Permission denied creating recording directory: ${e.message ?: directory.path}"
                false
            } catch (e: RuntimeException) {
                dirError = "Unable to prepare recording directory: ${e.message ?: directory.path}"
                false
            }
            if (!directoryReady) {
                addIssue(dirError ?: "Recording directory unavailable: ${directory.path}")
                return
            }

            val sm = try {
                context.getSystemService(SensorManager::class.java)
            } catch (e: RuntimeException) {
                addIssue("SensorManager unavailable: ${e.message ?: e::class.java.simpleName}")
                return
            }
            if (sm == null) {
                addIssue("SensorManager service unavailable")
                return
            }
            sensorManager = sm

            gyroSlot.sensor = safeDefaultSensor(sm, Sensor.TYPE_GYROSCOPE)
            accelSlot.sensor = safeDefaultSensor(sm, Sensor.TYPE_ACCELEROMETER)
            magSlot.sensor = safeDefaultSensor(sm, Sensor.TYPE_MAGNETIC_FIELD)
            pressureSlot.sensor = safeDefaultSensor(sm, Sensor.TYPE_PRESSURE)

            val gameRot = safeDefaultSensor(sm, Sensor.TYPE_GAME_ROTATION_VECTOR)
            if (gameRot != null) {
                attitudeSlot.sensor = gameRot
                attitudeSource = "game_rotation_vector"
            } else {
                val rot = safeDefaultSensor(sm, Sensor.TYPE_ROTATION_VECTOR)
                if (rot != null) {
                    attitudeSlot.sensor = rot
                    attitudeSource = "rotation_vector"
                }
            }
            if (attitudeSlot.sensor != null) {
                linearSlot.sensor = safeDefaultSensor(sm, Sensor.TYPE_LINEAR_ACCELERATION)
            }

            if (gyroSlot.sensor == null && accelSlot.sensor == null) {
                addIssue("No IMU hardware available (gyroscope and accelerometer missing)")
            } else {
                if (gyroSlot.sensor == null) {
                    addIssue("Gyroscope hardware unavailable; imu.csv will omit gyro samples")
                }
                if (accelSlot.sensor == null) {
                    addIssue("Accelerometer hardware unavailable; imu.csv will omit accelerometer samples")
                }
            }
            if (attitudeSlot.sensor == null) {
                addIssue("Attitude sensor unavailable; attitude.csv not recorded")
            }

            val hasAnySensor = listOf(gyroSlot, accelSlot, magSlot, attitudeSlot, pressureSlot)
                .any { it.sensor != null }
            if (!hasAnySensor) return

            val thread = try {
                HandlerThread("WitnessMotionSensors", Process.THREAD_PRIORITY_MORE_FAVORABLE).apply { start() }
            } catch (e: RuntimeException) {
                addIssue("Failed to start sensor thread: ${e.message ?: e::class.java.simpleName}")
                return
            }
            val looper = thread.looper
            if (looper == null) {
                addIssue("Sensor thread looper unavailable")
                return
            }
            val sensorHandler = Handler(looper)
            handlerThread = thread
            handler = sensorHandler

            registerSlot(sm, gyroSlot, PERIOD_IMU_US, sensorHandler)
            registerSlot(sm, accelSlot, PERIOD_IMU_US, sensorHandler)
            registerSlot(sm, magSlot, PERIOD_ATTITUDE_US, sensorHandler)
            registerSlot(sm, attitudeSlot, PERIOD_ATTITUDE_US, sensorHandler)
            if (attitudeSlot.registered) {
                registerSlot(sm, linearSlot, PERIOD_ATTITUDE_US, sensorHandler)
            }
            registerSlot(sm, pressureSlot, PERIOD_PRESSURE_US, sensorHandler)

            if (!anyRegistered) {
                thread.quitSafely()
                try {
                    thread.join(STOP_JOIN_TIMEOUT_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                handlerThread = null
                handler = null
            }
        }

        fun stop(): List<String> {
            val sm = sensorManager
            if (sm != null && anyRegistered) {
                try {
                    sm.unregisterListener(listener)
                } catch (e: RuntimeException) {
                    addIssue("Failed to unregister sensor listener: ${e.message ?: e::class.java.simpleName}")
                }
            }

            val thread = handlerThread
            val sensorHandler = handler
            if (thread != null && thread.isAlive) {
                val posted = sensorHandler?.post {
                    closeWritersOnce()
                    closedOnSensorThread = true
                } ?: false
                thread.quitSafely()
                try {
                    thread.join(STOP_JOIN_TIMEOUT_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    addIssue("Interrupted while stopping sensor thread")
                }
                if (thread.isAlive) {
                    accepting = false
                    thread.quit()
                    try {
                        thread.join(FORCE_JOIN_TIMEOUT_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    if (thread.isAlive) {
                        addIssue("Sensor thread did not terminate cleanly within timeout")
                    }
                }
                if (!thread.isAlive && (!posted || !closedOnSensorThread)) {
                    accepting = false
                    closeWritersOnce()
                }
            } else {
                accepting = false
                closeWritersOnce()
            }

            endElapsedNs = SystemClock.elapsedRealtimeNanos()
            val threadTerminated = thread == null || !thread.isAlive
            if (threadTerminated) {
                evaluateStreamHealth()
                if (directoryReady) {
                    writeInfoJson()
                }
            }
            return snapshotIssues()
        }

        private fun safeDefaultSensor(sm: SensorManager, type: Int): Sensor? = try {
            sm.getDefaultSensor(type)
        } catch (e: RuntimeException) {
            addIssue("Failed querying sensor type $type: ${e.message ?: e::class.java.simpleName}")
            null
        }

        private fun registerSlot(
            sm: SensorManager,
            slot: SensorSlot,
            desiredPeriodUs: Int,
            sensorHandler: Handler,
        ) {
            val sensor = slot.sensor ?: return
            val initialPeriodUs = if (sensor.minDelay > 0) {
                maxOf(desiredPeriodUs, sensor.minDelay)
            } else {
                desiredPeriodUs
            }

            val candidatePeriods = buildList {
                add(initialPeriodUs)
                if (initialPeriodUs < FALLBACK_PERIOD_US) add(FALLBACK_PERIOD_US)
                if (initialPeriodUs < FALLBACK_GAME_PERIOD_US) add(FALLBACK_GAME_PERIOD_US)
            }

            var lastFailure: String? = null
            for (periodUs in candidatePeriods) {
                try {
                    if (sm.registerListener(listener, sensor, periodUs, sensorHandler)) {
                        slot.registered = true
                        slot.requestedPeriodUs = periodUs
                        anyRegistered = true
                        if (periodUs > initialPeriodUs) {
                            addIssue("${slot.label} sampling rate downgraded to ${periodUs}us due to platform limit")
                        }
                        return
                    }
                    lastFailure = "registerListener returned false"
                    break
                } catch (e: SecurityException) {
                    lastFailure = e.message ?: "SecurityException"
                } catch (e: RuntimeException) {
                    lastFailure = e.message ?: e::class.java.simpleName
                    break
                }
            }

            addIssue("Failed to register ${slot.label} sensor: ${lastFailure ?: "unknown error"}")
        }

        private fun handleEvent(event: SensorEvent) {
            val sensor = event.sensor ?: return
            val values = event.values ?: return
            val nowElapsedNs = SystemClock.elapsedRealtimeNanos()
            val tsNs = if (event.timestamp > 0L) event.timestamp else nowElapsedNs

            when (sensor.type) {
                Sensor.TYPE_GYROSCOPE -> {
                    if (values.size < 3 || tsNs <= gyroSlot.lastTimestampNs) return
                    val rx = cleanZero(values[0].toDouble())
                    val ry = cleanZero(values[1].toDouble())
                    val rz = cleanZero(values[2].toDouble())
                    if (!rx.isFinite() || !ry.isFinite() || !rz.isFinite()) return
                    gyroSlot.lastTimestampNs = tsNs
                    gyroSlot.sampleCount += 1L
                    latestGyroNs = tsNs
                    latestGyroX = rx
                    latestGyroY = ry
                    latestGyroZ = rz
                    val row = formatImuRow(rowBuffer, tsNs, 'g', rx, ry, rz, 6)
                    imuWriter.writeRow(row, tsNs, nowElapsedNs)
                }

                Sensor.TYPE_ACCELEROMETER -> {
                    if (values.size < 3 || tsNs <= accelSlot.lastTimestampNs) return
                    val g = accelMps2ToWitnessG(values[0], values[1], values[2]) ?: return
                    accelSlot.lastTimestampNs = tsNs
                    accelSlot.sampleCount += 1L
                    latestAccelNs = tsNs
                    latestAccelX = g.x
                    latestAccelY = g.y
                    latestAccelZ = g.z
                    val row = formatImuRow(rowBuffer, tsNs, 'a', g.x, g.y, g.z, 6)
                    imuWriter.writeRow(row, tsNs, nowElapsedNs)
                }

                Sensor.TYPE_MAGNETIC_FIELD -> {
                    if (values.size < 3 || tsNs <= magSlot.lastTimestampNs) return
                    val mx = cleanZero(values[0].toDouble())
                    val my = cleanZero(values[1].toDouble())
                    val mz = cleanZero(values[2].toDouble())
                    if (!mx.isFinite() || !my.isFinite() || !mz.isFinite()) return
                    magSlot.lastTimestampNs = tsNs
                    magSlot.sampleCount += 1L
                    val row = formatImuRow(rowBuffer, tsNs, 'm', mx, my, mz, 4)
                    imuWriter.writeRow(row, tsNs, nowElapsedNs)
                }

                Sensor.TYPE_LINEAR_ACCELERATION -> {
                    if (values.size < 3 || tsNs <= linearSlot.lastTimestampNs) return
                    val u = linearAccelMps2ToWitnessG(values[0], values[1], values[2]) ?: return
                    linearSlot.lastTimestampNs = tsNs
                    linearSlot.sampleCount += 1L
                    latestLinearNs = tsNs
                    latestLinearX = u.x
                    latestLinearY = u.y
                    latestLinearZ = u.z
                }

                Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                    if (sensor.type != attitudeSlot.sensor?.type || tsNs <= attitudeSlot.lastTimestampNs) return
                    val q = rotationVectorToQuaternion(values, prevQuat) ?: return
                    val gravity = gravityFromQuaternion(q)
                    val user = when {
                        latestLinearNs != Long.MIN_VALUE && abs(tsNs - latestLinearNs) <= FRESHNESS_WINDOW_NS -> {
                            usedLinearAccel = true
                            Vec3(latestLinearX, latestLinearY, latestLinearZ)
                        }
                        latestAccelNs != Long.MIN_VALUE && abs(tsNs - latestAccelNs) <= FRESHNESS_WINDOW_NS -> {
                            usedAccelFallback = true
                            userAccelFromTotalAndGravity(
                                Vec3(latestAccelX, latestAccelY, latestAccelZ),
                                gravity,
                            )
                        }
                        else -> ZERO_VEC3
                    }
                    val rate = if (latestGyroNs != Long.MIN_VALUE && abs(tsNs - latestGyroNs) <= FRESHNESS_WINDOW_NS) {
                        Vec3(latestGyroX, latestGyroY, latestGyroZ)
                    } else {
                        ZERO_VEC3
                    }
                    prevQuat = q
                    attitudeSlot.lastTimestampNs = tsNs
                    attitudeSlot.sampleCount += 1L
                    val row = formatAttitudeRow(rowBuffer, tsNs, q, gravity, user, rate)
                    attitudeWriter.writeRow(row, tsNs, nowElapsedNs)
                }

                Sensor.TYPE_PRESSURE -> {
                    if (values.isEmpty() || tsNs <= pressureSlot.lastTimestampNs) return
                    val pressureHpa = values[0].toDouble()
                    val pressureKpa = pressureHpaToKpa(values[0]) ?: return
                    val altM = altitudeFromPressureHpa(pressureHpa) ?: return
                    if (baselineAltitudeM.isNaN()) {
                        baselineAltitudeM = altM
                        baselinePressureKpa = pressureKpa
                    }
                    val relM = relativeAltitudeM(pressureHpa, baselineAltitudeM) ?: return
                    pressureSlot.lastTimestampNs = tsNs
                    pressureSlot.sampleCount += 1L
                    val row = formatHeightRow(rowBuffer, tsNs, relM, pressureKpa)
                    heightWriter.writeRow(row, tsNs, nowElapsedNs)
                }
            }
        }

        private fun closeWritersOnce() {
            synchronized(closeLock) {
                accepting = false
                imuWriter.closeAndSync()
                attitudeWriter.closeAndSync()
                heightWriter.closeAndSync()
            }
        }

        private fun evaluateStreamHealth() {
            val durationS = (endElapsedNs - startElapsedNs).coerceAtLeast(0L) * 1e-9
            if (gyroSlot.registered && gyroSlot.sampleCount == 0L) {
                addIssue("Gyroscope registered but delivered no samples")
            }
            if (accelSlot.registered && accelSlot.sampleCount == 0L) {
                addIssue("Accelerometer registered but delivered no samples")
            }
            if (magSlot.registered && !gyroSlot.registered && !accelSlot.registered && imuWriter.rowCount == 0L) {
                addIssue("Magnetometer registered but delivered no samples; imu.csv not written")
            }
            if (attitudeSlot.registered && attitudeWriter.rowCount == 0L) {
                addIssue("Attitude sensor registered but delivered no samples; attitude.csv not written")
            }
            if (pressureSlot.registered && heightWriter.rowCount == 0L && durationS >= PRESSURE_ZERO_SAMPLE_MIN_DURATION_S) {
                addIssue("Barometer registered but delivered no samples; height.csv not written")
            }
        }

        private fun writeInfoJson() {
            val streams = buildList {
                if (imuWriter.rowCount > 0L) {
                    add(
                        StreamSummary(
                            key = "imu",
                            file = "imu.csv",
                            rows = imuWriter.rowCount,
                            firstTimestampNs = imuWriter.firstTimestampNs.takeIf { it != Long.MIN_VALUE },
                            lastTimestampNs = imuWriter.lastTimestampNs.takeIf { it != Long.MIN_VALUE },
                            counts = linkedMapOf(
                                "g" to gyroSlot.sampleCount,
                                "a" to accelSlot.sampleCount,
                                "m" to magSlot.sampleCount,
                            ),
                        ),
                    )
                }
                if (attitudeWriter.rowCount > 0L) {
                    add(
                        StreamSummary(
                            key = "attitude",
                            file = "attitude.csv",
                            rows = attitudeWriter.rowCount,
                            firstTimestampNs = attitudeWriter.firstTimestampNs.takeIf { it != Long.MIN_VALUE },
                            lastTimestampNs = attitudeWriter.lastTimestampNs.takeIf { it != Long.MIN_VALUE },
                        ),
                    )
                }
                if (heightWriter.rowCount > 0L) {
                    add(
                        StreamSummary(
                            key = "height",
                            file = "height.csv",
                            rows = heightWriter.rowCount,
                            firstTimestampNs = heightWriter.firstTimestampNs.takeIf { it != Long.MIN_VALUE },
                            lastTimestampNs = heightWriter.lastTimestampNs.takeIf { it != Long.MIN_VALUE },
                            baselinePressureKpa = baselinePressureKpa.takeIf { it.isFinite() },
                        ),
                    )
                }
            }

            val userAccelSource = when {
                usedLinearAccel -> "linear_acceleration"
                usedAccelFallback -> "accelerometer_minus_gravity"
                else -> null
            }

            val summary = SensorsInfoSummary(
                startElapsedNs = startElapsedNs,
                endElapsedNs = endElapsedNs,
                attitudeSource = attitudeSource,
                userAccelSource = userAccelSource,
                streams = streams,
                sensors = listOf(
                    gyroSlot.toSummary(),
                    accelSlot.toSummary(),
                    magSlot.toSummary(),
                    attitudeSlot.toSummary(),
                    linearSlot.toSummary(),
                    pressureSlot.toSummary(),
                ),
                healthIssues = snapshotIssues(),
            )

            val json = encodeSensorsInfoJson(summary)
            val sensorsDir = File(directory, "sensors")
            val target = File(sensorsDir, "info.json")
            val temp = File(sensorsDir, "info.json.tmp")
            try {
                if (!sensorsDir.exists() && !sensorsDir.mkdirs() && !sensorsDir.isDirectory) {
                    throw IOException("Cannot create ${sensorsDir.path}")
                }
                FileOutputStream(temp, false).use { fos ->
                    fos.write(json.toByteArray(StandardCharsets.UTF_8))
                    fos.flush()
                    fos.fd.sync()
                }
                if (!temp.renameTo(target)) {
                    FileOutputStream(target, false).use { fos ->
                        fos.write(json.toByteArray(StandardCharsets.UTF_8))
                        fos.flush()
                        fos.fd.sync()
                    }
                    temp.delete()
                }
            } catch (e: IOException) {
                temp.delete()
                addIssue("Failed to write sensors/info.json: ${e.message ?: e::class.java.simpleName}")
            } catch (e: SecurityException) {
                temp.delete()
                addIssue("Permission denied writing sensors/info.json: ${e.message ?: e::class.java.simpleName}")
            }
        }

        private fun addIssue(message: String) {
            synchronized(issuesLock) {
                issues.add(message)
            }
            Log.w(TAG, message)
        }

        private fun snapshotIssues(): List<String> = synchronized(issuesLock) {
            issues.toList()
        }
    }

    private companion object {
        const val TAG = "WitnessMotionRecorder"
        const val PERIOD_IMU_US = 5_000
        const val PERIOD_ATTITUDE_US = 10_000
        const val PERIOD_PRESSURE_US = 100_000
        const val FALLBACK_PERIOD_US = 10_000
        const val FALLBACK_GAME_PERIOD_US = 20_000
        const val FRESHNESS_WINDOW_NS = 500_000_000L
        const val PERIODIC_FLUSH_INTERVAL_NS = 1_000_000_000L
        const val STOP_JOIN_TIMEOUT_MS = 3_000L
        const val FORCE_JOIN_TIMEOUT_MS = 500L
        const val PRESSURE_ZERO_SAMPLE_MIN_DURATION_S = 1.5
        const val WRITE_BUFFER_BYTES = 32_768
    }
}
