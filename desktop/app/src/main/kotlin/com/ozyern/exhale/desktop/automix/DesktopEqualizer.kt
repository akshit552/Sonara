package com.ozyern.exhale.desktop.automix

import com.ozyern.exhale.desktop.data.EqualizerPresets
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tan

internal enum class EqFilterKind { BELL, LOW_SHELF, HIGH_SHELF }

internal class EqCurve(val gainsDb: FloatArray, val preampDb: Float) {
    companion object {
        val FLAT = EqCurve(FloatArray(EqualizerPresets.frequencies.size), 0f)

        fun fromBands(bandsDb: List<Int>): EqCurve {
            val count = EqualizerPresets.frequencies.size
            val gains = FloatArray(count) { i -> bandsDb.getOrElse(i) { 0 }.toFloat().coerceIn(-12f, 12f) }
            val peak = gains.maxOrNull()?.coerceAtLeast(0f) ?: 0f
            return EqCurve(gains, -peak)
        }
    }
}

/** 10-band Cytomic state-variable equalizer matching Sonara's EqualizerPresets.frequencies. */
internal class DesktopEqualizer {

    private class Tuning(val curve: EqCurve) {
        companion object {
            val OFF = Tuning(EqCurve.FLAT)
        }
    }

    @Volatile
    private var target: Tuning = Tuning.OFF

    private val slots = EqualizerPresets.frequencies.size
    private val slotKinds = Array(slots) { idx ->
        when (idx) {
            0 -> EqFilterKind.LOW_SHELF
            slots - 1 -> EqFilterKind.HIGH_SHELF
            else -> EqFilterKind.BELL
        }
    }

    private var channels = 0
    private var sampleRate = 0

    private val currentGainDb = FloatArray(slots)
    private var currentPreampDb = 0f

    private val coeffA1 = FloatArray(slots)
    private val coeffA2 = FloatArray(slots)
    private val coeffA3 = FloatArray(slots)
    private val mixInput = FloatArray(slots)
    private val mixBand = FloatArray(slots)
    private val mixLow = FloatArray(slots)

    private val activeSlots = IntArray(slots)
    private val running = BooleanArray(slots)

    private var state = FloatArray(0)
    private var preampLinear = 1f

    fun setTuning(enabled: Boolean, bandsDb: List<Int>) {
        target = if (enabled) Tuning(EqCurve.fromBands(bandsDb)) else Tuning.OFF
    }

    fun configure(channels: Int, sampleRate: Int) {
        if (channels == this.channels && sampleRate == this.sampleRate) return
        this.channels = channels.coerceAtLeast(1)
        this.sampleRate = sampleRate
        state = FloatArray(this.channels * slots * 2)
        running.fill(false)
        snapToTarget()
    }

    fun reset() {
        state.fill(0f)
        running.fill(false)
        snapToTarget()
    }

    fun process(block: FloatArray, count: Int) {
        if (count == 0 || channels == 0 || sampleRate == 0) return
        val tuning = target
        if (isFlat(tuning) && isSettled(tuning)) return

        var index = 0
        while (index < count) {
            val remaining = count - index
            val blockCount = minOf(remaining, GLIDE_FRAMES * channels)
            glideTowards(tuning)
            val active = prepareSections()
            preampLinear = 10f.pow(currentPreampDb / 20f)

            var at = index
            val end = index + blockCount
            while (at < end) {
                for (channel in 0 until channels) {
                    if (at >= end) break
                    var sample = block[at]
                    for (slot in 0 until active) {
                        sample = section(activeSlots[slot], channel, sample)
                    }
                    block[at] = sample * preampLinear
                    at++
                }
            }
            flushDenormals(active)
            index = end
        }
    }

    private fun snapToTarget() {
        val tuning = target
        tuning.curve.gainsDb.copyInto(currentGainDb)
        currentPreampDb = tuning.curve.preampDb
    }

    private fun glideTowards(tuning: Tuning) {
        for (slot in 0 until slots) {
            currentGainDb[slot] += (tuning.curve.gainsDb[slot] - currentGainDb[slot]) * GLIDE_RATE
        }
        currentPreampDb += (tuning.curve.preampDb - currentPreampDb) * GLIDE_RATE
    }

    private fun isFlat(tuning: Tuning): Boolean =
        abs(tuning.curve.preampDb) < SETTLED_DB &&
            tuning.curve.gainsDb.all { abs(it) < SETTLED_DB }

    private fun isSettled(tuning: Tuning): Boolean {
        if (abs(currentPreampDb - tuning.curve.preampDb) >= SETTLED_DB) return false
        for (slot in 0 until slots) {
            if (abs(currentGainDb[slot] - tuning.curve.gainsDb[slot]) >= SETTLED_DB) return false
        }
        return true
    }

    private fun prepareSections(): Int {
        var active = 0
        for (slot in 0 until slots) {
            if (abs(currentGainDb[slot]) >= SETTLED_DB) {
                updateCoefficients(slot)
                activeSlots[active++] = slot
                running[slot] = true
            } else if (running[slot]) {
                clearState(slot)
                running[slot] = false
            }
        }
        return active
    }

    private fun updateCoefficients(slot: Int) {
        val hz = EqualizerPresets.frequencies[slot].toFloat()
        val a = 10f.pow(currentGainDb[slot] / 40f)
        val q = BAND_Q
        val base = tan(PI * hz.coerceIn(MIN_HZ, sampleRate * MAX_FREQUENCY_FRACTION) / sampleRate).toFloat()
        val g: Float
        val k: Float
        when (slotKinds[slot]) {
            EqFilterKind.BELL -> {
                g = base
                k = 1f / (q * a)
                mixInput[slot] = 1f
                mixBand[slot] = k * (a * a - 1f)
                mixLow[slot] = 0f
            }
            EqFilterKind.LOW_SHELF -> {
                g = base / sqrt(a)
                k = 1f / q
                mixInput[slot] = 1f
                mixBand[slot] = k * (a - 1f)
                mixLow[slot] = a * a - 1f
            }
            EqFilterKind.HIGH_SHELF -> {
                g = base * sqrt(a)
                k = 1f / q
                mixInput[slot] = a * a
                mixBand[slot] = k * (1f - a) * a
                mixLow[slot] = 1f - a * a
            }
        }
        val d = 1f / (1f + g * (g + k))
        coeffA1[slot] = d
        coeffA2[slot] = g * d
        coeffA3[slot] = g * (g * d)
    }

    private fun section(slot: Int, channel: Int, input: Float): Float {
        val i = (channel * slots + slot) * 2
        val ic1 = state[i]
        val ic2 = state[i + 1]
        val v3 = input - ic2
        val v1 = coeffA1[slot] * ic1 + coeffA2[slot] * v3
        val v2 = ic2 + coeffA2[slot] * ic1 + coeffA3[slot] * v3
        state[i] = 2f * v1 - ic1
        state[i + 1] = 2f * v2 - ic2
        return mixInput[slot] * input + mixBand[slot] * v1 + mixLow[slot] * v2
    }

    private fun clearState(slot: Int) {
        for (channel in 0 until channels) {
            val i = (channel * slots + slot) * 2
            state[i] = 0f
            state[i + 1] = 0f
        }
    }

    private fun flushDenormals(active: Int) {
        for (index in 0 until active) {
            val slot = activeSlots[index]
            for (channel in 0 until channels) {
                val i = (channel * slots + slot) * 2
                if (abs(state[i]) < DENORMAL_FLOOR) state[i] = 0f
                if (abs(state[i + 1]) < DENORMAL_FLOOR) state[i + 1] = 0f
            }
        }
    }

    internal companion object {
        const val GLIDE_FRAMES = 64
        private const val GLIDE_RATE = 0.08f
        private const val SETTLED_DB = 0.01f
        private const val BAND_Q = 1.0f
        private const val MIN_HZ = 10f
        private const val MAX_FREQUENCY_FRACTION = 0.45f
        private const val DENORMAL_FLOOR = 1e-12f
    }
}
