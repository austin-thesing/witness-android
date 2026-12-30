package dev.witness.android.scan

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ScanDataTest {
    private val lens = Lens(640, 480, 400f, 402f, 316f, 243f)

    @Test fun depthSkipsPaddingAndRetainsFullUnsignedMillimetreRange() {
        val plane = ByteBuffer.allocateDirect(20).order(ByteOrder.LITTLE_ENDIAN)
        plane.position(2)
        plane.putShort(2, 0).putShort(6, 1250).putShort(14, 2300).putShort(18, -1)
        plane.order(ByteOrder.BIG_ENDIAN)
        val block = DepthMap.copy(lens.scaledTo(2, 2), plane, 12, 4).lzfse()
        assertEquals(2, plane.position())
        assertEquals(28, block.size)
        assertEquals("bvx-", String(block, 0, 4))
        val payload = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(16, payload.getInt(4))
        payload.position(8)
        assertArrayEquals(floatArrayOf(0f, 1.25f, 2.3f, 65.535f), FloatArray(4) { payload.float }, 0f)
        assertEquals("bvx$", String(block, 24, 4))
    }

    @Test fun calibrationUsesUnrotatedDepthResolution() {
        assertEquals(Lens(160, 120, 100f, 100.5f, 79f, 60.75f), lens.scaledTo(160, 120))
    }

    @Test fun roomPointsUseCameraSpaceNegativeZAndSkipUnknownOrDuplicatePixels() {
        val cloud = RoomPoints()
        val pose = floatArrayOf(1f,0f,0f,0f, 0f,1f,0f,0f, 0f,0f,1f,0f, 2f,1f,-1f,1f)
        val depth = DepthMap(Lens(2, 2, 2f, 2f, 1f, 1f), shortArrayOf(2000, 0, 0, 0))
        repeat(2) { cloud.add(depth, pose) }
        assertArrayEquals(floatArrayOf(1f, 2f, -3f), cloud.vertices.single(), 0f)
    }

    @Test fun cameraTimeKeepsSensorClockAndUnknownTimeKeepsFrameCadence() {
        val phone = ScanClock(true)
        assertEquals(900L, phone.toHost(100, 900, 950))
        assertNull(phone.estimatedOffset)
        val unknown = ScanClock(false)
        assertEquals(950L, unknown.toHost(100, 300, 950))
        assertEquals(990L, unknown.toHost(140, 340, 1050))
        assertEquals(850L, unknown.estimatedOffset)
    }

    @Test fun depthMatchesEitherClockExactlyAndRejectsRepeatedOrOlderMaps() {
        val history = DepthHistory()
        val a = DepthPose(100, 1100, 5010, FloatArray(16), lens)
        val b = DepthPose(200, 1200, 5110, FloatArray(16), lens)
        val c = DepthPose(300, 1300, 5210, FloatArray(16), lens)
        listOf(a, b, c).forEach(history::remember)
        assertNull(history.match(1201))
        assertEquals(b, history.match(1200))
        assertNull(history.match(200))
        assertNull(history.match(1100))
        assertEquals(c, history.match(300))
        assertEquals(1, history.unmatched)
        assertEquals(2, history.repeats)
    }

    @Test fun pixelDepthUsesUniqueArFrameEvenWhenCamera2HasADifferentOffset() {
        val history = DepthHistory()
        fun pose(t: Long) = DepthPose(t, t - 20_760_000L, t - 20_760_000L, FloatArray(16), lens)
        val a = pose(1_000_000_000L)
        val b = pose(1_033_630_000L)
        val c = pose(1_067_260_000L)
        listOf(a, b, c).forEach(history::remember)
        assertEquals(a, history.match(1_001_853_955L))
        assertNull(history.match(1_001_853_955L)) // repeated image
        assertNull(history.match(1_016_815_000L)) // between frames
        assertEquals(b, history.match(1_031_128_500L)) // delayed
        assertNull(history.match(1_001_853_955L)) // older image
        assertEquals(c, history.match(1_069_000_000L))
        assertEquals(3, history.adjusted)
        assertEquals(2_501_500L, history.maxAdjustmentNs)
    }

    @Test fun closeCandidatesAreNeverGuessed() {
        val history = DepthHistory()
        listOf(1_000_000_000L, 1_016_666_667L).forEach {
            history.remember(DepthPose(it, 0L, it, FloatArray(16), lens))
        }
        assertNull(history.match(1_008_000_000L))
        assertNull(history.match(900_000_000L))
        assertEquals(2, history.unmatched)
    }

    @Test fun onlyRetainedUnambiguousTrackedPosesCanMatch() {
        val history = DepthHistory()
        history.remember(DepthPose(100, 0, 10, FloatArray(16), lens))
        assertNull(history.match(0))
        history.remember(DepthPose(200, 1100, 1_000_000_011, FloatArray(16), lens))
        assertNull(history.match(100))
        history.remember(DepthPose(1100, 1500, 1_000_000_020, FloatArray(16), lens))
        assertNull(history.match(1100))
        history.rejected(1_000_000_020)
        assertNull(history.match(1500))
        assertEquals(4, history.unmatched)
    }

    @Test fun poseMatchesWitnessPathSchemaInColumnOrder() {
        val pose = floatArrayOf(1f,0f,0f,0f, 0f,1f,0f,0f, 0f,0f,1f,0f, 1.2f,2f,-4f,1f)
        val sample = ScanSample(12_125_000_000, pose, lens, 8_000_000, 240, null, null)
        val row = sample.pathLine(10)
        assertEquals('\n', row.last())
        val fields = row.trimEnd().split(',')
        val header = ScanSample.HEADER.trimEnd().split(',')
        assertEquals(28, header.size)
        assertEquals(header.size, fields.size)
        val values = header.zip(fields).toMap()
        assertEquals("12.125", values["t"])
        assertEquals("1.2", values["m03"])
        assertEquals("2.0", values["m13"])
        assertEquals("-4.0", values["m23"])
        assertEquals("400.0", values["fx"])
        assertEquals("0.008", values["exposure"])
        assertEquals("240", values["iso"])
        assertEquals("2", values["tracking"])
    }
}
