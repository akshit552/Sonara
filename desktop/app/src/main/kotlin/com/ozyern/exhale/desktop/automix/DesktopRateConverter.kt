package com.ozyern.exhale.desktop.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

internal class DesktopRateConverter(
    val fromRate: Int,
    val toRate: Int,
    private val channels: Int,
) {
    private val step = fromRate.toDouble() / toRate
    private val cutoff = minOf(1.0, toRate.toDouble() / fromRate) * CUTOFF_MARGIN
    private val reach = ZERO_CROSSINGS / cutoff
    private val reachFrames = ceil(reach).toInt()

    private val table = FloatArray((reach * TABLE_RESOLUTION).toInt() + 2) { index ->
        val x = index.toDouble() / TABLE_RESOLUTION
        if (x >= reach) {
            0f
        } else {
            val arg = PI * cutoff * x
            val sinc = if (x == 0.0) 1.0 else sin(arg) / arg
            val w = 0.42 + 0.5 * cos(PI * x / reach) + 0.08 * cos(2 * PI * x / reach)
            (cutoff * sinc * w).toFloat()
        }
    }

    private var held = FloatArray(4_096 * channels)
    private var heldFrames = reachFrames
    private var position = reachFrames.toDouble()
    private var output = FloatArray(0)

    var outputCount: Int = 0
        private set

    fun reset() {
        held.fill(0f)
        heldFrames = reachFrames
        position = reachFrames.toDouble()
        outputCount = 0
    }

    fun process(input: FloatArray, count: Int): FloatArray {
        append(input, count)
        val capacity = (((heldFrames - position) / step).toInt() + 2) * channels
        if (output.size < capacity) output = FloatArray(capacity)
        var produced = 0
        while (floor(position).toInt() + reachFrames < heldFrames) {
            render(position, produced)
            produced += channels
            position += step
        }
        val keepFrom = (floor(position).toInt() - reachFrames).coerceAtLeast(0)
        if (keepFrom > 0) {
            System.arraycopy(held, keepFrom * channels, held, 0, (heldFrames - keepFrom) * channels)
            heldFrames -= keepFrom
            position -= keepFrom
        }
        outputCount = produced
        return output
    }

    private fun render(at: Double, into: Int) {
        val centre = floor(at).toInt()
        val fraction = at - centre
        for (channel in 0 until channels) output[into + channel] = 0f
        var k = centre - reachFrames + 1
        val last = centre + reachFrames
        while (k <= last) {
            val distance = abs(fraction - (k - centre))
            val scaled = distance * TABLE_RESOLUTION
            val index = scaled.toInt()
            if (index < table.size - 1) {
                val blend = (scaled - index).toFloat()
                val weight = table[index] + (table[index + 1] - table[index]) * blend
                val base = k * channels
                for (channel in 0 until channels) output[into + channel] += held[base + channel] * weight
            }
            k++
        }
    }

    private fun append(input: FloatArray, count: Int) {
        val needed = heldFrames * channels + count
        if (held.size < needed) held = held.copyOf(maxOf(needed, held.size * 2))
        System.arraycopy(input, 0, held, heldFrames * channels, count)
        heldFrames += count / channels
    }

    private companion object {
        const val ZERO_CROSSINGS = 24
        const val TABLE_RESOLUTION = 512
        const val CUTOFF_MARGIN = 0.95
    }
}
