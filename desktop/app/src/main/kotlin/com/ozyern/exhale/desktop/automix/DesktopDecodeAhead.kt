package com.ozyern.exhale.desktop.automix

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal interface DesktopSampleSource {
    fun readSamples(): FloatArray?
    val sampleCount: Int
    fun seek(micros: Long): Boolean
    fun close()
}

internal enum class DesktopDecodeState {
    RUNNING,
    EOF,
    FAILED,
    CLOSED,
}

internal class DesktopDecodeAhead(
    private val source: DesktopSampleSource,
    val outputFormat: DesktopPcmFormat,
    val durationUs: Long?,
    val measuredFormat: DesktopStreamFormat?,
    private var aheadSamples: Int = outputFormat.sampleRate * outputFormat.channels * AHEAD_SECONDS,
    name: String = "Sonara-Decode",
) {
    private val lock = ReentrantLock()
    private val ready = lock.newCondition()
    private val wake = lock.newCondition()

    private val queue = ArrayDeque<FloatArray>()
    private var queuedSamples = 0
    private var lifecycle = DesktopDecodeState.RUNNING
    private var failure: Throwable? = null
    private var underrunSinceNanos = 0L
    private var pendingSeekUs: Long? = null
    private var generation = 0
    private var started = false

    var sampleCount: Int = 0
        private set

    private val worker = Thread(::decodeLoop, name).apply {
        isDaemon = true
        priority = Thread.NORM_PRIORITY + 1
        start()
    }

    fun prepareForPlayback() = lock.withLock {
        aheadSamples = maxOf(aheadSamples, outputFormat.sampleRate * outputFormat.channels * AHEAD_SECONDS)
        wake.signalAll()
    }

    fun awaitBuffered(minSamples: Int, timeoutMillis: Long): Boolean = lock.withLock {
        require(minSamples > 0) { "minSamples must be positive" }
        require(timeoutMillis >= 0L) { "timeoutMillis must not be negative" }
        var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (queuedSamples < minSamples && lifecycle == DesktopDecodeState.RUNNING && remaining > 0L) {
            remaining = ready.awaitNanos(remaining)
        }
        queuedSamples >= minSamples
    }

    fun readSamples(): FloatArray? = readSamples(Long.MAX_VALUE)

    fun readSamples(maxWaitMillis: Long): FloatArray? = lock.withLock {
        if (queue.isEmpty() && lifecycle == DesktopDecodeState.RUNNING) {
            val waitedFrom = System.nanoTime()
            if (maxWaitMillis == Long.MAX_VALUE) {
                while (queue.isEmpty() && lifecycle == DesktopDecodeState.RUNNING) ready.await()
            } else {
                var remaining = TimeUnit.MILLISECONDS.toNanos(maxWaitMillis.coerceAtLeast(0L))
                while (queue.isEmpty() && lifecycle == DesktopDecodeState.RUNNING && remaining > 0L) {
                    remaining = ready.awaitNanos(remaining)
                }
            }
            val waitedMs = (System.nanoTime() - waitedFrom) / 1_000_000
            if (started && queue.isNotEmpty() && waitedMs >= STARVED_LOG_MS) {
                DesktopTrackLog.log("decode-ahead recovered after waiting ${waitedMs}ms for the decoder")
            }
        }
        val block = queue.removeFirstOrNull()
        if (block == null) {
            sampleCount = 0
            if (lifecycle == DesktopDecodeState.RUNNING) {
                if (underrunSinceNanos == 0L) {
                    underrunSinceNanos = System.nanoTime()
                    if (started && DesktopPlaybackDiagnostics.enabled) DesktopPlaybackDiagnostics.underruns.incrementAndGet()
                }
            } else {
                underrunSinceNanos = 0L
            }
            return null
        }
        underrunSinceNanos = 0L
        queuedSamples -= block.size
        started = true
        wake.signal()
        sampleCount = block.size
        block
    }

    val state: DesktopDecodeState
        get() = lock.withLock { lifecycle }

    val bufferedDurationUs: Long
        get() = lock.withLock {
            val framesPerSec = outputFormat.sampleRate.coerceAtLeast(1).toLong() * outputFormat.channels.coerceAtLeast(1)
            (queuedSamples.toLong() * 1_000_000L) / framesPerSec
        }

    val failureCause: Throwable?
        get() = lock.withLock { failure }

    val underrunMillis: Long
        get() = lock.withLock {
            if (underrunSinceNanos == 0L) 0L
            else (System.nanoTime() - underrunSinceNanos).coerceAtLeast(0L) / 1_000_000
        }

    fun seek(micros: Long): Boolean {
        lock.withLock {
            if (lifecycle == DesktopDecodeState.CLOSED || lifecycle == DesktopDecodeState.FAILED) return false
            generation++
            queue.clear()
            queuedSamples = 0
            lifecycle = DesktopDecodeState.RUNNING
            failure = null
            underrunSinceNanos = 0L
            started = false
            pendingSeekUs = micros
            wake.signalAll()
            ready.signalAll()
        }
        return true
    }

    fun close() {
        lock.withLock {
            if (lifecycle == DesktopDecodeState.CLOSED) return
            lifecycle = DesktopDecodeState.CLOSED
            queue.clear()
            queuedSamples = 0
            underrunSinceNanos = 0L
            wake.signalAll()
            ready.signalAll()
        }
        worker.interrupt()
    }

    private fun decodeLoop() {
        var terminalFailure: Throwable? = null
        try {
            while (true) {
                var seekTo: Long? = null
                val decodingFor = lock.withLock {
                    while (
                        lifecycle != DesktopDecodeState.CLOSED &&
                        lifecycle != DesktopDecodeState.FAILED &&
                        pendingSeekUs == null &&
                        (lifecycle == DesktopDecodeState.EOF || queuedSamples >= aheadSamples)
                    ) {
                        wake.await()
                    }
                    if (lifecycle == DesktopDecodeState.CLOSED || lifecycle == DesktopDecodeState.FAILED) return
                    seekTo = pendingSeekUs
                    pendingSeekUs = null
                    generation
                }

                val micros = seekTo
                if (micros != null) {
                    if (!source.seek(micros)) {
                        error("decode-ahead: seek to ${micros / 1_000}ms failed")
                    }
                    continue
                }

                val decoded = source.readSamples()?.copyOf(source.sampleCount)
                lock.withLock {
                    if (decodingFor != generation) return@withLock
                    if (lifecycle == DesktopDecodeState.CLOSED || lifecycle == DesktopDecodeState.FAILED) {
                        return@withLock
                    }
                    if (decoded == null) {
                        lifecycle = DesktopDecodeState.EOF
                        underrunSinceNanos = 0L
                    } else if (decoded.isNotEmpty()) {
                        queue.addLast(decoded)
                        queuedSamples += decoded.size
                    }
                    ready.signalAll()
                }
            }
        } catch (interrupted: InterruptedException) {
            val expected = lock.withLock { lifecycle == DesktopDecodeState.CLOSED }
            if (!expected) terminalFailure = interrupted
        } catch (failed: Throwable) {
            terminalFailure = failed
        } finally {
            val closeFailure = runCatching { source.close() }.exceptionOrNull()
            val unexpected = terminalFailure ?: closeFailure
            var report: Throwable? = null
            lock.withLock {
                if (lifecycle != DesktopDecodeState.CLOSED) {
                    report = unexpected ?: IllegalStateException("decode worker stopped unexpectedly")
                    failure = report
                    lifecycle = DesktopDecodeState.FAILED
                    underrunSinceNanos = 0L
                }
                ready.signalAll()
                wake.signalAll()
            }
            report?.let { failed ->
                val message = failed.message?.takeIf { it.isNotBlank() } ?: failed.javaClass.simpleName
                runCatching { DesktopTrackLog.log("decode-ahead worker failed: $message") }
            }
        }
    }

    private companion object {
        const val AHEAD_SECONDS = 8
        const val STARVED_LOG_MS = 20L
    }
}
