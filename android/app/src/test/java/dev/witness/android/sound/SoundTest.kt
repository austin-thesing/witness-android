package dev.witness.android.sound

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin

class SoundTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun writesMonoWaveAcrossPartialReads() {
        val file = File(folder.root, "wild_01_wild.wav")
        PcmWave(file).use {
            it.write(shortArrayOf(0x1234, -1, 12), 2)
            it.write(shortArrayOf(Short.MIN_VALUE), 1)
            assertFalse(file.exists())
        }
        val bytes = file.readBytes()
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(bytes, 0, 4))
        assertEquals(bytes.size - 8, data.getInt(4))
        assertEquals("WAVEfmt ", String(bytes, 8, 8))
        assertEquals(1, data.getShort(20).toInt())
        assertEquals(1, data.getShort(22).toInt())
        assertEquals(48_000, data.getInt(24))
        assertEquals(96_000, data.getInt(28))
        assertEquals(2, data.getShort(32).toInt())
        assertEquals(16, data.getShort(34).toInt())
        assertEquals("data", String(bytes, 36, 4))
        assertEquals(6, data.getInt(40))
        assertArrayEquals(byteArrayOf(0x34, 0x12, -1, -1, 0, -128), bytes.copyOfRange(44, bytes.size))
        assertThrows(IllegalStateException::class.java) { PcmWave(file) }
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun rejectsOversizeOrMisalignedRiffPayloads() {
        val header = PcmWave.header(0xffffffdaL)
        val data = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0xfffffffeL, data.getInt(4).toLong() and 0xffffffffL)
        assertThrows(IllegalArgumentException::class.java) { PcmWave.header(0xffffffdcL) }
        assertThrows(IllegalArgumentException::class.java) { PcmWave.header(3) }
    }

    @Test fun neverPublishesEmptyCapture() {
        val file = File(folder.root, "empty.wav")
        PcmWave(file).close()
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun silentSamplesUseFiniteFloorAndClippedSamplesPreservePeakPosition() {
        val meter = AudioLevels()
        meter.ingest(ShortArray(SAMPLE_RATE), SAMPLE_RATE)
        assertEquals(-96.0, meter.rmsDb, 0.0)
        assertEquals(-96.0, meter.integratedLufs, 0.0)
        assertEquals(1f, meter.ingest(shortArrayOf(0, Short.MAX_VALUE, Short.MIN_VALUE), 3), 0f)
        assertEquals(2L, meter.clipped)
        assertEquals(SAMPLE_RATE.toLong() + 2, meter.peakFrame)
        assertEquals(0.0, meter.peakDb, 0.0)
    }

    @Test fun measuresReferenceSineAcrossReadsAndGatesSilence() {
        val meter = AudioLevels()
        val tone = ShortArray(CHUNK_SAMPLES) { (16384 * sin(2 * Math.PI * 1000 * it / SAMPLE_RATE)).toInt().toShort() }
        repeat(100) { meter.ingest(tone, tone.size) }
        assertEquals(2.0, meter.duration, 0.0)
        assertEquals(-6.02, meter.peakDb, .01)
        assertEquals(-9.03, meter.rmsDb, .01)
        assertEquals(-9.0, meter.integratedLufs, .1)
        meter.ingest(ShortArray(3 * SAMPLE_RATE), 3 * SAMPLE_RATE)
        assertEquals(-9.0, meter.integratedLufs, .5)
        assertEquals(-96.0, meter.momentaryLufs, 0.0)
    }

    @Test fun flagsRoomToneTransientWithoutCountingEachBlockAsANewSpike() {
        val meter = AudioLevels()
        val quiet = ShortArray(SAMPLE_RATE) { 32 }
        val loud = ShortArray(SAMPLE_RATE / 5) { 8192 }
        meter.ingest(quiet, quiet.size)
        meter.ingest(loud, loud.size)
        assertEquals(-60.2, meter.noiseFloorDb, .1)
        assertEquals(1.0, meter.spikes.single().seconds, .001)
        assertEquals(48.16, meter.spikes.single().deltaDb, .1)
    }
}
