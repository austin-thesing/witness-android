package dev.witness.android.scan

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ScanWriterTest {
    @get:Rule val directory = TemporaryFolder()
    private val lens = Lens(2, 2, 2f, 2f, 1f, 1f)
    private val pose = FloatArray(16) { if (it % 5 == 0) 1f else 0f }

    @Test fun stopDrainsFramesAndWritesIndependentDepthBlocksWithIndexedOffsets() {
        val writer = ScanWriter(directory.root, true)
        for (i in 0..1) {
            val map = DepthMap(lens, ShortArray(4) { ((i + 1) * 1000).toShort() })
            val cloud = Features(intArrayOf(16), floatArrayOf(i.toFloat(), 2f, 3f, 0.4f + i * 0.5f))
            val time = 1_000_000_000L + i * 500_000_000L
            val aligned = AlignedDepth(DepthPose(time, time, time, pose, lens), map)
            writer.enqueue(ScanSample(time, pose, lens, null, null, aligned, cloud))
        }
        assertEquals(emptyList<String>(), writer.finish(null))
        val scan = directory.root.resolve("scan")
        val info = JSONObject(scan.resolve("info.json").readText())
        assertEquals(2, info.getInt("frames"))
        assertEquals(2, info.getInt("room_depth_frames"))
        assertEquals(1, info.getInt("feature_points"))
        assertEquals(8, info.getInt("depth_points"))
        assertTrue(scan.resolve("room_depth.ply").length() > 8 * 12)
        assertEquals(0.5, info.getDouble("seconds"), 0.0)
        assertEquals(3, scan.resolve("path.csv").readLines().size)
        val index = scan.resolve("room_depth.csv").readLines()
        assertEquals(listOf("frame,t,offset,bytes,width,height,type", "0,1.0,0,28,2,2,f32", "1,1.5,28,28,2,2,f32"), index)
        val depth = ByteBuffer.wrap(scan.resolve("room_depth.bin").readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(56, depth.remaining())
        assertEquals(1f, depth.getFloat(8), 0f)
        assertEquals(2f, depth.getFloat(36), 0f)
        val cloud = scan.resolve("point_cloud.ply").readBytes()
        val vertex = ByteBuffer.wrap(cloud, cloud.size - 16, 16).order(ByteOrder.LITTLE_ENDIAN)
        assertArrayEquals(floatArrayOf(1f, 2f, 3f, 0.9f), FloatArray(4) { vertex.float }, 0f)
    }

    @Test fun pixelClockOffsetsWriteMapsAtTheMatchingVideoTimes() {
        // Observed (AR frame minus sensor, depth image minus sensor) offsets
        // in ns on a Pixel 10 Pro. Replace actual capture times and all content.
        val offsets = listOf(
            21_429_423L to 22_613_955L, 21_000_329L to 22_613_955L,
            20_919_861L to 22_613_955L, 20_897_179L to 22_613_955L,
            20_760_423L to 22_613_955L, 20_792_908L to 22_613_955L,
            20_744_530L to 22_613_955L, 20_717_754L to 22_613_955L,
            20_694_417L to 22_613_955L, 20_700_621L to 22_613_955L
        )
        val writer = ScanWriter(directory.root, true)
        val times = offsets.mapIndexed { i, (ar, image) ->
            val host = 10_000_000_000L + i * 33_630_000L
            val frame = DepthPose(host + ar, host, host, pose, lens)
            writer.depthHistory.remember(frame)
            val matched = checkNotNull(writer.depthHistory.match(host + image))
            val depth = AlignedDepth(matched, DepthMap(lens, ShortArray(4) { 2000 }))
            writer.enqueue(ScanSample(host, pose, lens, null, null, depth, null))
            host / 1e9
        }
        assertEquals(emptyList<String>(), writer.finish(null))
        val scan = directory.root.resolve("scan")
        val info = JSONObject(scan.resolve("info.json").readText())
        assertEquals(times.size, info.getInt("room_depth_frames"))
        assertEquals(0, info.getInt("depth_unmatched"))
        assertEquals(times.size, info.getInt("depth_adjusted"))
        assertEquals(times.size * 28L, scan.resolve("room_depth.bin").length())
        for (index in listOf("path.csv", "room_depth.csv")) {
            assertEquals(times, scan.resolve(index).readLines().drop(1).map { it.split(',')[1].toDouble() })
        }
    }

    @Test fun delayedMapKeepsOriginalTimeLensAndPoseEvenAfterCameraMoves() {
        val writer = ScanWriter(directory.root, true)
        val original = DepthPose(100, 900, 10_000_000_000, pose, lens)
        val moved = DepthPose(200, 1000, 10_500_000_000,
            pose.copyOf().apply { this[12] = 50f }, lens.copy(fx = 5f))
        writer.depthHistory.remember(original)
        writer.enqueue(ScanSample(original.timeNs, original.pose, lens, null, null, null, null))
        writer.depthHistory.remember(moved)
        val source = checkNotNull(writer.depthHistory.match(900))
        val depth = AlignedDepth(source, DepthMap(source.texture, shortArrayOf(2000, 0, 0, 0)))
        writer.enqueue(ScanSample(moved.timeNs, moved.pose, lens, null, null, depth, null))
        assertEquals(emptyList<String>(), writer.finish(null))
        val scan = directory.root.resolve("scan")
        assertEquals("0,10.0,0,28,2,2,f32", scan.resolve("room_depth.csv").readLines().last())
        val metadata = JSONObject(scan.resolve("info.json").readText())
        assertEquals(1, metadata.getInt("depth_delayed"))
        assertEquals(2.0, JSONObject(scan.resolve("room_depth_camera.json").readText()).getDouble("fx"), 0.0)
        val bytes = scan.resolve("room_depth.ply").readBytes()
        val xyz = ByteBuffer.wrap(bytes, bytes.size - 12, 12).order(ByteOrder.LITTLE_ENDIAN)
        assertArrayEquals(floatArrayOf(-1f, 1f, -2f), FloatArray(3) { xyz.float }, 0f)
    }

    @Test fun missingAndUnmatchedDepthProduceDistinctDiagnostics() {
        for (stale in listOf(false, true)) {
            val root = directory.newFolder()
            val writer = ScanWriter(root, true)
            writer.enqueue(ScanSample(1000, pose, lens, null, null, null, null))
            if (stale) writer.depthHistory.match(500) else writer.depthHistory.unavailable()
            val issue = writer.finish(null).single()
            val info = JSONObject(root.resolve("scan/info.json").readText())
            assertEquals(if (stale) 1 else 0, info.getInt("depth_unmatched"))
            assertEquals(if (stale) 0 else 1, info.getInt("depth_unavailable"))
            assertTrue(if (stale) "no matching tracked pose" in issue else "returned no depth" in issue)
            assertFalse(root.resolve("scan/room_depth.bin").exists())
        }
    }

    @Test fun pathOnlyScanOmitsDepthAndReportsLostTracking() {
        val writer = ScanWriter(directory.root, false)
        writer.lostTracking()
        writer.enqueue(ScanSample(12_000_000_000, pose, lens, null, null, null, null))
        val warnings = writer.finish(1_000_000_000)
        assertEquals(1, warnings.size)
        val scan = directory.root.resolve("scan")
        val info = JSONObject(scan.resolve("info.json").readText())
        assertEquals(1, info.getInt("untracked_frames"))
        assertTrue(info.getBoolean("clock_estimated"))
        assertEquals(1.0, info.getDouble("estimated_ar_to_host_s"), 0.0)
        assertFalse(scan.resolve("room_depth.csv").exists())
        assertFalse(scan.resolve("room_depth.bin").exists())
        assertFalse(scan.resolve("point_cloud.ply").exists())
    }
}
