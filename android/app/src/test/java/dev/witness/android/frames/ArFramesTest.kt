package dev.witness.android.frames

import dev.witness.android.json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArFramesTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = folder.root
    private val lens = Intrinsics(870.5, 872.0, 646.0, 355.0)
    private fun sample(time: Long, camera: Long? = time) = ArSample(
        time, camera, time + 85_000_000L, lens, 10_000_000L, 200, 1.8, 5.2,
    )
    private fun rows(name: String) = root.resolve("take/$name.csv").readLines().drop(1).map { it.split(',') }

    @Test fun encodedSamplesKeepExactPoseTimeAcrossLeadingInternalAndTrailingEncoderGaps() {
        val times = List(5) { 7_000_000_801L + it * 33_333_333L }
        ArFrames(root, false, 1280, 720, 30, 90, false).use { frames ->
            times.forEach { frames.add(sample(it)) }
            val encoded = listOf(times[1], times[3]).map { it / 1000L * 1000L }
            val warnings = frames.writeTables(encoded, sequenceOf(0L, 66_664L), 0)
            assertTrue(warnings.single().contains("3 submitted"))
        }
        val detail = rows("frames_v2")
        assertEquals(listOf("1", "3"), detail.map { it[2] })
        assertEquals(listOf(times[1], times[3]).map { it / NS_PER_SECOND }, detail.map { it[3].toDouble() })
        assertEquals(listOf("0", "66664"), detail.map { it[5] })
        assertEquals(listOf("870.5", "872.0", "646.0", "355.0"), detail[0].subList(21, 25))
        assertEquals(listOf("0.01", "200", "1.8"), detail.first().subList(9, 12))
        assertEquals(listOf("0", "2", "4"), rows("drops").map { it[3] })
        for ((name, count) in mapOf("frames" to 14, "frames_v2" to 36, "android_camera" to 5, "drops" to 8)) {
            rows(name).forEach { assertEquals(name, count, it.size) }
        }
        val info = root.json("take/info.json")
        assertEquals(2, info.getInt("back_frames"))
        assertEquals(3, info.getInt("dropped"))
        assertEquals(times[1] / NS_PER_SECOND,
            info.getJSONObject("cameras").getJSONObject("back").getDouble("first_pts_host"), 0.0)
        assertEquals(870.5, root.json("lenses.json").getJSONObject("back").getDouble("fx"), 0.0)
        assertFalse(root.resolve("take/ar_camera.part").exists())
    }

    @Test fun frontCameraClockCanDifferAndLongExposureIsNotADrop() {
        val times = listOf(3_000_000_000L, 3_100_000_000L)
        ArFrames(root, true, 1280, 720, 30, 270, true).use { frames ->
            frames.add(sample(times[0], 900L))
            frames.add(sample(times[1], null))
            val warnings = frames.writeTables(times, sequenceOf(45_000L, 145_000L), 1)
            assertTrue(warnings.single().contains("clock estimated"))
        }
        val info = root.json("take/info.json")
        assertEquals("take/face.mp4", info.getString("sound_in"))
        assertEquals(2, info.getInt("face_frames"))
        assertEquals(0, info.getInt("dropped"))
        assertEquals(listOf("900", ""), rows("android_camera").map { it[1] })
        assertEquals(listOf("5.2", "5.2"), rows("android_camera").map { it[3] })
        assertEquals(listOf("3.0", "3.1"), rows("frames").map { it[2] })
    }

    @Test fun anUnmatchedEncodedFrameKeepsItsOwnTimeAndEmptyMetadata() {
        ArFrames(root, false, 1280, 720, 30, 0, true).use { frames ->
            frames.add(sample(5_033_333_333L))
            val warnings = frames.writeTables(listOf(5_000_000_000L, 5_033_333_000L), sequenceOf(0L, 33_333L), 0)
            assertTrue(warnings.any { it.contains("1 of 2") })
            assertTrue(warnings.any { it.contains("microphone") })
        }
        assertTrue(rows("frames").first().drop(3).all { it.isEmpty() })
        assertEquals("5.0", rows("frames").first()[2])
        assertEquals("5.033333333", rows("frames").last()[2])
    }

    @Test fun incompatibleMuxedTimelineIsNeverLabelledAsSynchronized() {
        ArFrames(root, false, 1280, 720, 30, 90, false).use { frames ->
            assertThrows(IllegalStateException::class.java) {
                frames.writeTables(listOf(9_000_000_000L, 9_033_333_000L), sequenceOf(0L, 66_667L), 0)
            }
        }
        assertFalse(root.resolve("take/info.json").exists())
        assertFalse(root.resolve("take/ar_camera.part").exists())
    }
}
