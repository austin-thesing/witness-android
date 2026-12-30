package dev.witness.android.sound

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10

/** Streaming mono metering. Keep samples on disk, only 100 ms summaries in memory. */
internal class AudioLevels {
    private var peak = 0.0
    private var energy = 0.0
    private var low = 0.0
    private var lowMid = 0.0
    private var lowEnergy = 0.0
    private var midEnergy = 0.0
    private var highEnergy = 0.0
    private val lowMix = 1 - exp(-2 * Math.PI * 200 / SAMPLE_RATE)
    private val midMix = 1 - exp(-2 * Math.PI * 2500 / SAMPLE_RATE)
    private var blockPeak = 0.0
    private var blockEnergy = 0.0
    private val weighted = DoubleArray(4)
    private val loudnessBlocks = mutableListOf<Double>()
    val history = ArrayDeque<Double>()
    val spikes = mutableListOf<Spike>()
    var frames = 0L
        private set
    var peakFrame = 0L
        private set
    var clipped = 0L
        private set

    data class Spike(val seconds: Double, val peakDb: Double, val deltaDb: Double)

    // ITU-R BS.1770 K-weighting at 48 kHz, as in Witness's AudioMeterEngine.
    private val shelf = Filter(1.53512485958697, -2.69169618940638, 1.19839281085285,
        -1.69065929318241, 0.73248077416044)
    private val highPass = Filter(1.0, -2.0, 1.0, -1.99004745483398, 0.99007225036621)

    private class Filter(
        val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double
    ) {
        var s1 = 0.0
        var s2 = 0.0
        fun process(x: Double): Double {
            val y = b0 * x + s1
            s1 = b1 * x - a1 * y + s2
            s2 = b2 * x - a2 * y
            return y
        }
    }

    val duration get() = frames.toDouble() / SAMPLE_RATE
    val peakDb get() = db(peak * peak)
    val rmsDb get() = db(energy / frames.coerceAtLeast(1))
    val lowDb get() = db(lowEnergy / frames.coerceAtLeast(1))
    val midDb get() = db(midEnergy / frames.coerceAtLeast(1))
    val highDb get() = db(highEnergy / frames.coerceAtLeast(1))
    val noiseFloorDb: Double get() {
        val valid = history.filter { it > -90 }.sorted()
        return if (valid.isEmpty()) rmsDb else valid[valid.size / 10]
    }
    val momentaryLufs: Double get() {
        // A partial block has already replaced the oldest full one in the ring.
        val partial = frames % BLOCK
        val window = if (partial == 0L) BLOCK * 4L else BLOCK * 3L + partial
        return loudness(weighted.sum() / frames.coerceIn(1, window))
    }
    val integratedLufs: Double get() {
        if (loudnessBlocks.isEmpty()) return -96.0
        val gate = loudnessBlocks.average() * .1
        return loudness(loudnessBlocks.filter { it >= gate }.average())
    }

    fun ingest(pcm: ShortArray, count: Int): Float {
        var chunkPeak = 0.0
        for (i in 0 until count) {
            val raw = pcm[i]
            val x = raw / 32768.0
            if (raw == Short.MIN_VALUE || raw == Short.MAX_VALUE) clipped++
            chunkPeak = maxOf(chunkPeak, abs(x))
            blockPeak = maxOf(blockPeak, abs(x))
            if (abs(x) > peak) {
                peak = abs(x)
                peakFrame = frames
            }
            low += (x - low) * lowMix
            lowMid += (x - lowMid) * midMix
            lowEnergy += low * low
            midEnergy += (lowMid - low) * (lowMid - low)
            highEnergy += (x - lowMid) * (x - lowMid)
            energy += x * x
            blockEnergy += x * x
            val k = highPass.process(shelf.process(x))
            val slot = (frames / BLOCK % 4).toInt()
            if (frames % BLOCK == 0L) weighted[slot] = 0.0
            weighted[slot] += k * k
            frames++
            if (frames % BLOCK == 0L) finishBlock()
        }
        return chunkPeak.toFloat()
    }

    private fun finishBlock() {
        // Integrated loudness uses overlapping 400 ms windows at 100 ms intervals.
        if (frames >= BLOCK * 4 && momentaryLufs > -70) loudnessBlocks += weighted.sum() / (BLOCK * 4)
        val current = db(blockEnergy / BLOCK)
        if (history.size >= 10 && spikes.size < 500) {
            val delta = current - noiseFloorDb
            if (delta > 12 && duration - (spikes.lastOrNull()?.seconds ?: -1.0) > .4) {
                spikes += Spike(duration - .1, db(blockPeak * blockPeak), delta)
            }
        }
        if (history.size == 300) history.removeFirst()
        history.addLast(current)
        blockPeak = 0.0
        blockEnergy = 0.0
    }

    private fun loudness(power: Double) = (db(power) - .691).coerceAtLeast(-96.0)
    private fun db(power: Double) = (10 * log10(power)).coerceAtLeast(-96.0)

    private companion object {
        const val BLOCK = SAMPLE_RATE / 10
    }
}
