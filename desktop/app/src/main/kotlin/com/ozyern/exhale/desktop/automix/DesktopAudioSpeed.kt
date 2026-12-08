package com.ozyern.exhale.desktop.automix

import kotlin.math.abs
import kotlin.math.roundToInt

/** Playback speed without a change of pitch (WSOLA). */
internal class DesktopAudioSpeed(
    private val channels: Int,
    sampleRate: Int,
) {
    @Volatile
    var speed: Float = 1f

    private val hop = (sampleRate * 0.028f).roundToInt().coerceAtLeast(64)
    private val search = (sampleRate * 0.007f).roundToInt().coerceAtLeast(16)

    private var pending = FloatArray(0)
    private var pendingFrames = 0
    private var tail = FloatArray(hop * channels)
    private var hasTail = false
    private var readFrom = 0
    private var lastJoin = 0
    private var lastOffset = 0
    private var output = FloatArray(0)
    private var engaged = false

    var outputCount: Int = 0
        private set

    fun process(input: FloatArray, count: Int): FloatArray {
        val rate = speed
        if (abs(rate - 1f) < 0.001f && !engaged) {
            reset()
            outputCount = count
            return input
        }
        engaged = true

        append(input, count)
        val advance = (hop * rate).roundToInt().coerceAtLeast(1)
        val needed = 2 * hop + search
        var produced = 0
        var read = readFrom

        while (pendingFrames - read >= needed + search) {
            produced = window(read, produced)
            read += advance
        }

        val drop = minOf(read - search, if (hasTail) lastJoin + hop else read).coerceAtLeast(0)
        consume(drop)
        readFrom = read - drop
        lastJoin -= drop
        outputCount = produced
        return output
    }

    fun drain(): FloatArray {
        val from = if (hasTail) lastJoin + hop else readFrom
        val rest = (pendingFrames - from).coerceAtLeast(0)
        grow(rest * channels)
        System.arraycopy(pending, from * channels, output, 0, rest * channels)
        reset()
        outputCount = rest * channels
        return output
    }

    private fun window(read: Int, produced: Int): Int {
        val at = if (hasTail) read + bestOffset(read) else read
        lastJoin = at
        grow(produced + hop * channels)
        for (frame in 0 until hop) {
            val weight = frame.toFloat() / hop
            for (channel in 0 until channels) {
                val incoming = pending[(at + frame) * channels + channel]
                val outgoing = if (hasTail) tail[frame * channels + channel] else incoming
                output[produced + frame * channels + channel] =
                    outgoing * (1f - weight) + incoming * weight
            }
        }
        System.arraycopy(pending, (at + hop) * channels, tail, 0, hop * channels)
        hasTail = true
        lastOffset = at - read
        return produced + hop * channels
    }

    private fun bestOffset(from: Int): Int {
        var bestOffset = lastOffset.coerceIn(-search, search)
        var best = score(from + bestOffset)
        var offset = -search
        while (offset <= search) {
            if (offset != bestOffset) {
                val candidate = score(from + offset)
                if (candidate > best + JOIN_MARGIN * abs(best)) {
                    best = candidate
                    bestOffset = offset
                }
            }
            offset++
        }
        return bestOffset
    }

    private fun score(start: Int): Float {
        if (start < 0 || start + hop > pendingFrames) return Float.NEGATIVE_INFINITY
        var dot = 0f
        var energy = 0f
        var frame = 0
        while (frame < hop) {
            var t = 0f
            var p = 0f
            for (channel in 0 until channels) {
                t += tail[frame * channels + channel]
                p += pending[(start + frame) * channels + channel]
            }
            dot += t * p
            energy += p * p
            frame += 4
        }
        return dot / kotlin.math.sqrt(energy + 1e-9f)
    }

    private fun append(input: FloatArray, count: Int) {
        val frames = count / channels
        val required = (pendingFrames + frames) * channels
        if (pending.size < required) pending = pending.copyOf(maxOf(required, pending.size * 2))
        System.arraycopy(input, 0, pending, pendingFrames * channels, frames * channels)
        pendingFrames += frames
    }

    private fun consume(frames: Int) {
        if (frames <= 0) return
        val remaining = pendingFrames - frames
        System.arraycopy(pending, frames * channels, pending, 0, remaining * channels)
        pendingFrames = remaining
    }

    private fun grow(required: Int) {
        if (output.size < required) output = output.copyOf(maxOf(required, output.size * 2))
    }

    fun reset() {
        pendingFrames = 0
        hasTail = false
        engaged = false
        readFrom = 0
        lastJoin = 0
        lastOffset = 0
        outputCount = 0
    }

    private companion object {
        const val JOIN_MARGIN = 0.001f
    }
}
