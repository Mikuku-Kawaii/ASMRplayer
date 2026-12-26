package com.asmrplayer.core

import kotlin.math.*

/** Mono/stereo BS.1770 K weighting. Coefficients use the bilinear-transform analogue parameters.
 * Measurement only: never filter the audible signal with this weighting. */
internal class KWeighting(private val rate: Int, private val channels: Int) {
    private class Filter(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double, channels: Int) {
        val z1 = DoubleArray(channels); val z2 = DoubleArray(channels)
        fun sample(x: Double, ch: Int): Double {
            val y = b0*x + z1[ch]; z1[ch] = b1*x - a1*y + z2[ch]; z2[ch] = b2*x - a2*y
            return y
        }
    }
    private fun filter(hp: Boolean): Filter {
        val k = tan(PI * (if (hp) 38.13547087602444 else 1681.974450955533) / rate)
        val q = if (hp) 0.5003270373238773 else 0.7071752369554196
        val a0 = 1 + k/q + k*k
        val vh = 10.0.pow(3.999843853973347 / 20)
        val vb = vh.pow(0.4996667741545416)
        return Filter(if (hp) 1.0 else (vh + vb*k/q + k*k)/a0,
            if (hp) -2.0 else 2*(k*k-vh)/a0, if (hp) 1.0 else (vh-vb*k/q+k*k)/a0,
            2*(k*k-1)/a0, (1-k/q+k*k)/a0, channels)
    }
    private val shelf = filter(false); private val highPass = filter(true)
    fun sample(x: Double, channel: Int) = highPass.sample(shelf.sample(x, channel), channel)
}

data class LoudnessMeasurement(val lufs: Double?, val peak: Double, val frames: Long) {
    fun gainDb(target: Double, maxBoost: Double): Double = lufs?.takeIf { it > -50.0 }
        ?.let { (target-it).coerceIn(-36.0, maxBoost) } ?: 0.0

    // A brief intro is less representative than a full scan. Don't chase silence or a fade-in.
    fun previewGainDb(target: Double, maxBoost: Double): Double =
        if (lufs == null || lufs < -40.0) 0.0
        else (target-lufs).coerceIn(-6.0, min(3.0, maxBoost))
}

/** 400 ms blocks / 100 ms hops; -70 LUFS absolute and -10 LU relative gates.
 * Fixed histogram (0.01 LU bins) bounds memory independently of track duration.
 * Peak is a sample peak, NOT an oversampled true-peak measurement. */
class IntegratedLoudness(private val rate: Int, private val channels: Int) {
    init { require(rate in 8000..384000 && channels in 1..2) }
    private val weighting = KWeighting(rate, channels)
    private val hop = max(1, (rate*0.1).roundToInt())
    private val ring = DoubleArray(4)
    private val sums = DoubleArray(10001)
    private val counts = LongArray(10001)
    private var partial = 0.0; private var partFrames = 0; private var hops = 0L
    private var peak = 0.0; private var frames = 0L
    fun add(input: FloatArray, count: Int = input.size) {
        require(count in 0..input.size && count % channels == 0)
        for (i in 0 until count step channels) {
            for (ch in 0 until channels) {
                val x = input[i+ch].toDouble(); require(x.isFinite())
                peak = max(peak, abs(x)); val y = weighting.sample(x, ch); partial += y*y
            }
            frames++; partFrames++
            if (partFrames == hop) {
                ring[(hops % 4).toInt()] = partial/hop; hops++; partial = 0.0; partFrames = 0
                if (hops >= 4) {
                    val energy = ring.sum()/4
                    val lu = -0.691 + 10*log10(max(energy, 1e-30))
                    if (lu >= -70) {
                        val bin = ((lu+70)*100).roundToInt().coerceIn(0, sums.lastIndex)
                        sums[bin] += energy; counts[bin]++
                    }
                }
            }
        }
    }
    fun result(): LoudnessMeasurement {
        val count = counts.sum()
        if (count == 0L) return LoudnessMeasurement(null, peak, frames)
        val gate = max(-70.0, -0.691 + 10*log10(sums.sum()/count) - 10)
        var energy = 0.0; var kept = 0L
        for (i in sums.indices) if (counts[i] > 0 && -0.691 + 10*log10(sums[i]/counts[i]) >= gate) {
            energy += sums[i]; kept += counts[i]
        }
        return LoudnessMeasurement(if (kept > 0) -0.691 + 10*log10(energy/kept) else null, peak, frames)
    }
}

/** Net gain, including track matching. The noise gate sees the unamplified input.
 * The default neutral range is -26 .. -17. Track matching alone keeps its full
 * correction, while using both modes gives local dynamics priority. */
internal fun listeningGainDb(lu: Double, config: DspConfig, normalizationDb: Double): Double {
    if (config.bypass || (!config.leveler && !config.normalize)) return 0.0
    val track = when {
        !config.normalize -> 0.0
        config.leveler -> normalizationDb.coerceIn(-3.0, 3.0)
        else -> normalizationDb
    }
    val delta = lu + track - config.targetLufs
    val correction = when {
        !config.leveler -> 0.0
        delta > 6.0 -> -min(12.0, (delta - 6.0) * 0.75)
        delta < -3.0 -> min(config.maxBoostDb, (-3.0 - delta) * 0.6)
        else -> 0.0
    }
    val net = min(config.maxBoostDb, track + correction)
    return if (net <= 0.0) net else net * ((lu + 50.0) / 10.0).coerceIn(0.0, 1.0)
}

/** One envelope for both ears. Short blocks let the first quiet word recover
 * without waiting for a previous loud event to leave a 400 ms meter window. */
internal class LoudnessLeveler(private val rate: Int, channels: Int) {
    private val weighting = KWeighting(rate, channels)
    private val block = (rate * 0.01).roundToInt()
    private var blockEnergy = 0.0
    private var target = 0.0
    private var tick = 0
    private val attack = 1-exp(-1.0/(rate*0.006))
    private val recovery = 1-exp(-1.0/(rate*0.055))
    private val lift = 1-exp(-1.0/(rate*0.12))
    var gainDb = 0.0; private set
    fun detect(sample: Double, channel: Int) { val y = weighting.sample(sample, channel); blockEnergy += y*y }
    fun frame(config: DspConfig, normalizationDb: Double): Double {
        if (++tick >= block) {
            val lu = -0.691 + 10*log10(max(blockEnergy / tick, 1e-30))
            target = listeningGainDb(lu, config, normalizationDb)
            blockEnergy = 0.0
            tick = 0
        }
        if (config.bypass || (!config.leveler && !config.normalize)) {
            gainDb = 0.0
            return 1.0
        }
        val smoothing = when {
            target < gainDb -> attack
            gainDb < 0.0 -> recovery
            else -> lift
        }
        gainDb += (target-gainDb)*smoothing
        return 10.0.pow(gainDb/20)
    }
}
