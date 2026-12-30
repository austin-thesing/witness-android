package dev.witness.android.sound

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val SAMPLE_RATE = 48_000
internal const val CHUNK_SAMPLES = SAMPLE_RATE / 50

/** A single-channel little-endian PCM stream. Publish only after the header is complete. */
internal class PcmWave(private val destination: File) : Closeable {
    private val part = File(destination.parentFile, destination.name + ".part")
    private val bytes = ByteArray(CHUNK_SAMPLES * 2)
    private val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    private val file: RandomAccessFile
    private var length = 0L

    init {
        check(!destination.exists() && part.createNewFile()) { "Audio file already exists" }
        try {
            file = RandomAccessFile(part, "rw")
            try {
                file.write(header(0))
            } catch (e: Exception) {
                file.close()
                throw e
            }
        } catch (e: Exception) {
            part.delete()
            throw e
        }
    }

    fun write(pcm: ShortArray, count: Int) {
        require(count in 1..CHUNK_SAMPLES && count <= pcm.size)
        check(length + count * 2 <= MAX_BYTES) { "Reached the 4 GB WAV limit" }
        samples.rewind()
        samples.put(pcm, 0, count)
        file.write(bytes, 0, count * 2)
        length += count * 2
    }

    override fun close() {
        if (length == 0L) {
            file.close()
            part.delete()
            return
        }
        file.use {
            // If a write failed halfway through a block, keep only complete samples.
            it.setLength(44 + length)
            it.seek(0)
            it.write(header(length))
            it.fd.sync()
        }
        check(part.renameTo(destination)) { "Could not finalize ${destination.name}" }
    }

    companion object {
        private const val MAX_BYTES = 0xffffffffL - 36

        internal fun header(dataSize: Long): ByteArray {
            require(dataSize in 0..MAX_BYTES && dataSize % 2 == 0L)
            return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray())
                putInt((36 + dataSize).toInt())
                put("WAVEfmt ".toByteArray())
                putInt(16)
                putShort(1) // PCM
                putShort(1) // mono
                putInt(SAMPLE_RATE)
                putInt(SAMPLE_RATE * 2)
                putShort(2)
                putShort(16)
                put("data".toByteArray())
                putInt(dataSize.toInt())
            }.array()
        }
    }
}
