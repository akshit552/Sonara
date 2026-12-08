package com.ozyern.exhale.desktop.automix

internal class DesktopPlayhead {

    private class Segment(val frame: Long, val sourceUs: Double, val usPerFrame: Double)

    private val segments = ArrayDeque<Segment>()

    fun reset(frame: Long, sourceUs: Long, usPerFrame: Double) {
        segments.clear()
        segments.addLast(Segment(frame, sourceUs.toDouble(), usPerFrame))
    }

    fun change(frame: Long, usPerFrame: Double, skippedUs: Double = 0.0) {
        val last = segments.lastOrNull() ?: return reset(frame, skippedUs.toLong(), usPerFrame)
        if (skippedUs <= 0.0 && usPerFrame == last.usPerFrame) return
        val at = maxOf(frame, last.frame)
        val sourceUs = last.sourceUs + (at - last.frame) * last.usPerFrame + skippedUs.coerceAtLeast(0.0)
        if (at == last.frame) segments.removeLast()
        segments.addLast(Segment(at, sourceUs, usPerFrame))
        while (segments.size > MAX_SEGMENTS) segments.removeFirst()
    }

    fun at(frame: Long): Long {
        while (segments.size > 1 && segments[1].frame <= frame) segments.removeFirst()
        return peek(frame)
    }

    fun peek(frame: Long): Long {
        val segment = segments.lastOrNull { it.frame <= frame } ?: segments.firstOrNull() ?: return 0L
        return (segment.sourceUs + (frame - segment.frame).coerceAtLeast(0L) * segment.usPerFrame).toLong()
    }

    private companion object {
        const val MAX_SEGMENTS = 1_024
    }
}
