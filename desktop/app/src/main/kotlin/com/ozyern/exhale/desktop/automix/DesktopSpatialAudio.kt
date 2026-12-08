package com.ozyern.exhale.desktop.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

internal class DesktopSpatialAudio(private val channels: Int, sampleRate: Int) {

    @Volatile
    var enabled: Boolean = false

    val applies: Boolean = channels == 2

    private val widthGain = 2.5f
    private val outputGain = 0.82f
    private val crossfeedGain = 0.2f
    private val lowpassCoeff = 0.3f

    private val delayFrames = (sampleRate * DELAY_MS / 1000f).roundToInt().coerceAtLeast(1)
    private var delayLeft = FloatArray(delayFrames)
    private var delayRight = FloatArray(delayFrames)
    private var delayIndex = 0
    private var lowpassLeft = 0f
    private var lowpassRight = 0f

    fun process(samples: FloatArray, count: Int) {
        if (!enabled || !applies) return
        var index = 0
        while (index + 1 < count) {
            val left = samples[index]
            val right = samples[index + 1]

            val mid = (left + right) * 0.5f
            val side = (left - right) * 0.5f * widthGain
            var widenedLeft = mid + side
            var widenedRight = mid - side

            lowpassLeft += lowpassCoeff * (delayRight[delayIndex] - lowpassLeft)
            lowpassRight += lowpassCoeff * (delayLeft[delayIndex] - lowpassRight)
            widenedLeft += lowpassLeft * crossfeedGain
            widenedRight += lowpassRight * crossfeedGain

            delayLeft[delayIndex] = left
            delayRight[delayIndex] = right
            delayIndex = (delayIndex + 1) % delayFrames

            samples[index] = widenedLeft * outputGain
            samples[index + 1] = widenedRight * outputGain
            index += 2
        }
    }

    fun reset() {
        delayLeft.fill(0f)
        delayRight.fill(0f)
        delayIndex = 0
        lowpassLeft = 0f
        lowpassRight = 0f
    }

    private companion object {
        const val DELAY_MS = 15
    }
}

internal class DesktopEightDAudio(private val channels: Int, private val sampleRate: Int) {

    @Volatile
    var enabled: Boolean = false

    @Volatile
    var rateHz: Float = 0.125f

    private val delayFrames = (sampleRate * 0.00066f).roundToInt().coerceAtLeast(1)
    private val delayLeft = FloatArray(delayFrames)
    private val delayRight = FloatArray(delayFrames)
    private var delayIndex = 0
    private var shadeLeft = 0f
    private var shadeRight = 0f
    private val lowpassAlpha = (1.0 - kotlin.math.exp(-2.0 * PI * 3200.0 / sampleRate.coerceAtLeast(1))).toFloat()
    private var phase = 0.0

    fun process(samples: FloatArray, count: Int) {
        if (!enabled || channels != 2 || sampleRate <= 0) return
        val hz = rateHz.coerceIn(0.05f, 0.4f).toDouble()
        val phaseStep = 2.0 * PI * hz / sampleRate
        val depth = 0.85
        var i = 0
        while (i + 1 < count) {
            val l = samples[i]
            val r = samples[i + 1]

            val pan = sin(phase) * depth
            val behind = max(0.0, -cos(phase)) * depth
            val angle = (pan + 1.0) * PI / 4.0

            val delayedL = delayLeft[delayIndex]
            val delayedR = delayRight[delayIndex]
            delayLeft[delayIndex] = l
            delayRight[delayIndex] = r
            delayIndex = (delayIndex + 1) % delayFrames

            shadeLeft += lowpassAlpha * (l - shadeLeft)
            shadeRight += lowpassAlpha * (r - shadeRight)

            val farL = max(0.0, pan).toFloat()
            val farR = max(0.0, -pan).toFloat()
            val mixL = l + (delayedL - l) * farL
            val mixR = r + (delayedR - r) * farR

            val b = behind.toFloat()
            val shadedL = mixL + (shadeLeft - mixL) * b * 0.55f
            val shadedR = mixR + (shadeRight - mixR) * b * 0.55f
            val rearAtten = 1f - b * 0.16f

            samples[i] = (shadedL * cos(angle).toFloat() * 1.4142f * rearAtten).coerceIn(-0.98f, 0.98f)
            samples[i + 1] = (shadedR * sin(angle).toFloat() * 1.4142f * rearAtten).coerceIn(-0.98f, 0.98f)

            phase += phaseStep
            if (phase >= 2.0 * PI) phase -= 2.0 * PI
            i += 2
        }
    }

    fun reset() {
        delayLeft.fill(0f)
        delayRight.fill(0f)
        delayIndex = 0
        shadeLeft = 0f
        shadeRight = 0f
        phase = 0.0
    }
}

internal class DesktopSilenceSkipper(private val channels: Int, sampleRate: Int) {

    @Volatile
    var enabled: Boolean = false

    private val minSilenceFrames = (sampleRate * MIN_SILENCE_US / 1_000_000L).toInt()
    private val keptFrames = (sampleRate * KEPT_EACH_END_US / 1_000_000L).toInt().coerceAtLeast(1)

    private var pending = FloatArray(minSilenceFrames * channels)
    private var pendingFrames = 0
    private var tail = FloatArray(keptFrames * channels)
    private var tailFrames = 0
    private var tailWrite = 0
    private var skipping = false
    private var output = FloatArray(0)

    var outputCount: Int = 0
        private set

    var skippedFrames: Long = 0L
        private set

    fun process(samples: FloatArray, count: Int): FloatArray {
        if (!enabled) {
            outputCount = count
            return samples
        }
        grow(count + (pendingFrames + keptFrames) * channels)
        var produced = 0
        var index = 0

        while (index + channels <= count) {
            if (isSilent(samples, index)) {
                if (skipping) {
                    val at = tailWrite * channels
                    System.arraycopy(samples, index, tail, at, channels)
                    tailWrite = (tailWrite + 1) % keptFrames
                    tailFrames = minOf(tailFrames + 1, keptFrames)
                    skippedFrames++
                } else {
                    System.arraycopy(samples, index, pending, pendingFrames * channels, channels)
                    pendingFrames++
                    if (pendingFrames >= minSilenceFrames) {
                        produced = emit(pending, keptFrames * channels, produced, attenuate = true)
                        skippedFrames += (pendingFrames - keptFrames).toLong()
                        pendingFrames = 0
                        tailFrames = 0
                        tailWrite = 0
                        skipping = true
                    }
                }
            } else {
                produced = when {
                    skipping -> emitTail(produced)
                    pendingFrames > 0 -> emit(pending, pendingFrames * channels, produced, attenuate = false)
                    else -> produced
                }
                pendingFrames = 0
                skipping = false
                grow(produced + channels)
                System.arraycopy(samples, index, output, produced, channels)
                produced += channels
            }
            index += channels
        }

        outputCount = produced
        return output
    }

    private fun emitTail(produced: Int): Int {
        if (tailFrames == 0) return produced
        grow(produced + tailFrames * channels)
        var at = produced
        val start = if (tailFrames < keptFrames) 0 else tailWrite
        repeat(tailFrames) { step ->
            val frame = (start + step) % keptFrames
            System.arraycopy(tail, frame * channels, output, at, channels)
            at += channels
        }
        for (index in produced until at) output[index] *= KEPT_VOLUME
        tailFrames = 0
        tailWrite = 0
        return at
    }

    private fun emit(source: FloatArray, length: Int, produced: Int, attenuate: Boolean): Int {
        grow(produced + length)
        System.arraycopy(source, 0, output, produced, length)
        if (attenuate) for (index in produced until produced + length) output[index] *= KEPT_VOLUME
        return produced + length
    }

    private fun isSilent(samples: FloatArray, at: Int): Boolean {
        for (channel in 0 until channels) {
            if (abs(samples[at + channel]) > THRESHOLD) return false
        }
        return true
    }

    private fun grow(required: Int) {
        if (output.size < required) output = output.copyOf(maxOf(required, output.size * 2))
    }

    fun reset() {
        pendingFrames = 0
        tailFrames = 0
        tailWrite = 0
        skipping = false
        skippedFrames = 0
    }

    private companion object {
        const val MIN_SILENCE_US = 1_000_000L
        const val KEPT_EACH_END_US = 100_000L
        const val THRESHOLD = 1024f / 32_768f
        const val KEPT_VOLUME = 0.1f
    }
}
