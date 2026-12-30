package dev.witness.android.frames

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FrameLedgerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun cropMapsFactoryIntrinsicsIntoSensorOrientedMovie() {
        val array = Viewport(0.0, 0.0, 4000.0, 3000.0)
        val output = array.fit(1920, 1080)
        assertEquals(Viewport(0.0, 375.0, 4000.0, 2250.0), output)
        val k = Intrinsics(2400.0, 2500.0, 2000.0, 1500.0)
        assertEquals(Intrinsics(1152.0, 1200.0, 960.0, 540.0), output.project(k, array, 1.0, 1920))
    }

    @Test fun postZoomCropIsEquivalentToTheSameSensorCrop() {
        val array = Viewport(0.0, 0.0, 4000.0, 3000.0)
        val k = Intrinsics(2500.0, 2400.0, 1996.0, 1510.0)
        val sensorCrop = Viewport(1000.0, 750.0, 2000.0, 1500.0)
        assertEquals(
            sensorCrop.fit(1920, 1080).project(k, array, 1.0, 1920),
            array.fit(1920, 1080).project(k, array, 2.0, 1920),
        )
        assertEquals(600.0, array.fit(1920, 1080).project(k, array, 0.5, 1920).fx, 1e-6)
    }

    @Test fun noDuplicateMetadataWhenEncoderRepeatsAFrame() {
        val first = row(0)
        val second = row(33_333)
        val matcher = FrameMatcher(listOf(first, second).iterator(), 30)
        assertEquals(first, matcher.match(2_000_000_000))
        assertNull(matcher.match(2_000_000_000))
        assertEquals(second, matcher.match(2_033_331_000))
    }

    @Test fun rowsFollowPresentationTimestampsAcrossGapsAndMissingCallbacks() {
        val dir = folder.newFolder()
        val callbackRows = listOf(0L, 33_333L, 66_667L, 133_333L).map { row(it) }
        val times = sequenceOf(50_000L, 150_000L, 116_667L, 183_333L).presentationOrder()
        val stats = FrameTables(dir, "back", 30).write(
            FrameMatcher(callbackRows.iterator(), 30), times.iterator(), 10_000_000, 0, "rec709", "tv",
        )
        assertEquals(4, stats.written)
        assertEquals(1, stats.drops)
        assertEquals(1, stats.missed)
        assertEquals(2.01, stats.firstHost, 1e-9)
        assertEquals(2.143333, stats.lastHost, 1e-9)
        val counts = mapOf("frames" to 14, "frames_v2" to 36, "drops" to 8, "android_camera" to 5)
        for ((name, columns) in counts) {
            val file = dir.resolve("$name.csv")
            assertTrue(file.readText().endsWith("\n"))
            val lines = file.readLines()
            assertEquals(if (name == "drops") 2 else 5, lines.size)
            lines.forEach { assertEquals(name, columns, it.split(',').size) }
        }
        val rows = dir.resolve("frames_v2.csv").readLines().drop(1).map { it.split(',') }
        assertEquals(listOf("0", "2", "3", "4"), rows.map { it[2] })
        assertEquals(listOf("50000", "116667", "150000", "183333"), rows.map { it[5] })
        assertEquals(listOf("0", "66667", "", "133333"), rows.map { it[8] })
        assertEquals("rec709", rows[2][33])
        assertEquals("tv", rows[2][34])
        assertEquals("1", dir.resolve("drops.csv").readLines()[1].split(',')[3])
    }

    @Test fun absentCallbacksRetainOneEmptyRowPerSampleAtEstimatedTimes() {
        val dir = folder.newFolder()
        val stats = FrameTables(dir, "face", 24).write(
            FrameMatcher(emptyList<FrameRow>().iterator(), 24),
            listOf(1234L, 42_901L).iterator(), 0, 3_000_000_000, "", "",
        )
        assertEquals(2, stats.missed)
        assertEquals(0, stats.drops)
        assertEquals(3.041667, stats.lastHost, 1e-9)
        assertTrue(dir.resolve("frames.csv").readLines().last().split(',').drop(3).all(String::isEmpty))
    }

    @Test fun variableExposureIntervalsDoNotBecomeDroppedFrames() {
        val dir = folder.newFolder()
        val stats = FrameTables(dir, "face", 30, variableRate = true).write(
            FrameMatcher(listOf(row(0), row(66_667)).iterator(), 30),
            listOf(0L, 66_667L).iterator(), 0, 0, "", "",
        )
        assertEquals(0, stats.missed)
        assertEquals(0, stats.drops)
        assertEquals(1, dir.resolve("drops.csv").readLines().size)
    }

    @Test fun movieReorderingUsesBoundedLookAhead() {
        var consumed = 0
        val infinite = generateSequence(0L) { it + 1 }.onEach { consumed++ }
        assertEquals(listOf(0L, 1L), infinite.presentationOrder().take(2).toList())
        assertEquals(18, consumed)
    }

    @Test fun csvNeverInsertsExtraFieldsOrNonFiniteNumbers() {
        assertEquals("x;y z,,,", csv("x,y\nz", Double.NaN, Double.POSITIVE_INFINITY, null))
    }

    private fun row(deltaUs: Long) = FrameRow(
        2_000_000_000 + deltaUs * 1000, "$deltaUs$EMPTY_LEGACY", "$deltaUs$EMPTY_DETAIL", "0,4.3,1.0",
    )
}
