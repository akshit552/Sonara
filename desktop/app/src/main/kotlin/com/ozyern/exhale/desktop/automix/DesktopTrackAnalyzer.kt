package com.ozyern.exhale.desktop.automix

import com.ozyern.exhale.desktop.player.StreamResolver
import com.ozyern.exhale.innertube.models.SongItem
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.max

internal class DesktopTrackAnalyzer(
    private val performance: () -> AutomixPerformanceMode = { AutomixPerformanceMode.BALANCED },
    private val stopped: () -> Boolean = { false },
    private val models: DesktopAutomixModelManager? = null,
    private val onAnalysed: (String) -> Unit = {},
    private val persistResult: ((String, TrackAnalysis) -> Unit)? = null,
    private val loopRegion: ((DesktopStream, Double, Double, Int, () -> Boolean) -> LoopRegion?)? = null,
) {
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(null, runnable, "Sonara-Analysis", ANALYSIS_STACK_BYTES).apply {
            isDaemon = true
        }
    }

    private val store = AnalysisStore {
        DesktopAnalysisRuntime.analysisHome().resolve("upstream-b690dc14-v2").also { it.mkdirs() }
    }

    private val results = synchronizedBoundedMap<String, TrackAnalysis>(MAX_CACHED_ANALYSES)
    private val measurements = synchronizedBoundedMap<String, DesktopAnalysisMeasurement>(MAX_CACHED_ANALYSES)
    private val checkedCache = synchronizedBoundedMap<String, Boolean>(MAX_CACHED_ANALYSES)
    private val running = ConcurrentHashMap.newKeySet<String>()

    private data class AnalysisJob(val song: SongItem, val stream: DesktopStream?, val seconds: Double)
    private val pending = DesktopAutomixWorkQueue<AnalysisJob>()
    private val schedulerLock = Any()
    private var drainScheduled = false
    private val activeTaskId = ThreadLocal<String?>()

    private val failed = Collections.newSetFromMap(
        synchronizedBoundedMap<String, Boolean>(MAX_CACHED_FAILURES),
    )
    private val failedAt = synchronizedBoundedMap<String, Long>(MAX_CACHED_FAILURES)
    private val warnedNoAnalyser = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun inferenceThreads(): Int = performance().inferenceThreads.coerceAtMost(
        (Runtime.getRuntime().availableProcessors() - 2).coerceAtLeast(1),
    )

    private fun modelPath(name: String): String = models?.path(name) ?: DesktopAnalysisRuntime.modelPath(name)

    private val vocals by lazy {
        VocalTracker({ modelPath(VocalTracker.MODEL_ASSET) }, { inferenceThreads() })
    }
    private var vocalsUsed = false
    private var beatsUsed = false
    private val released = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun cancelled(): Boolean {
        val active = activeTaskId.get()
        return released.get() || Thread.currentThread().isInterrupted || stopped() ||
            (active != null && !pending.isRelevant(active))
    }

    private val beats by lazy {
        BeatTracker(
            modelPath = { modelPath(BeatTracker.MODEL_ASSET) },
            inferenceThreads = { inferenceThreads() },
        )
    }

    fun focusOn(currentTrackId: String?, nextTrackId: String?) {
        pending.focus(currentTrackId, nextTrackId)
    }

    fun playbackAnalysisFor(trackId: String): TrackAnalysis =
        results[trackId] ?: TrackAnalysis(trackId = trackId)

    fun analysisFor(trackId: String): TrackAnalysis =
        results[trackId] ?: restored(trackId) ?: TrackAnalysis(trackId = trackId)

    private fun restored(trackId: String): TrackAnalysis? =
        store.load(trackId)?.let { cached ->
            val unique = cached.downbeats.distinct()
            val analysis = if (unique.size == cached.downbeats.size) cached else cached.copy(downbeats = unique)
            measurements[trackId] = DesktopAnalysisMeasurement(cacheHit = true)
            results[trackId] = analysis
            analysis
        }

    fun measurementFor(trackId: String): DesktopAnalysisMeasurement? = measurements[trackId]

    fun stateFor(trackId: String): TrackAnalysisState = when {
        trackId.isBlank() -> TrackAnalysisState.WAITING
        results[trackId]?.isUsable == true ->
            if (trackId in running) TrackAnalysisState.REFINING else TrackAnalysisState.ANALYSED
        trackId in running -> TrackAnalysisState.ANALYSING
        warnedNoAnalyser.get() || trackId in failed || results.containsKey(trackId) -> TrackAnalysisState.FAILED
        else -> TrackAnalysisState.WAITING
    }

    fun request(song: SongItem, stream: DesktopStream?, durationSeconds: Double) {
        val trackId = song.id
        if (trackId.isBlank() || durationSeconds <= 0 || cancelled() || !pending.isRelevant(trackId)) return
        if (results[trackId]?.isUsable == true) return
        if (checkedCache[trackId] == true && (warnedNoAnalyser.get() || !modelsReady())) return
        failedAt[trackId]?.let { if (System.currentTimeMillis() - it < RETRY_AFTER_MS) return }
        val source = stream?.takeIf { it.isLocalFile || it.analysisVideoId == trackId }
        val job = AnalysisJob(song, source, durationSeconds)
        synchronized(schedulerLock) {
            if (trackId in running || !pending.offer(trackId, job)) return
            if (!drainScheduled) {
                drainScheduled = true
                try {
                    worker.execute(::drainRequests)
                } catch (closed: java.util.concurrent.RejectedExecutionException) {
                    drainScheduled = false
                    pending.clear()
                    if (!released.get()) throw closed
                }
            }
        }
    }

    private fun drainRequests() {
        while (!released.get()) {
            val picked = synchronized(schedulerLock) {
                pending.poll().also {
                    if (it == null) drainScheduled = false
                    else running.add(it.first)
                }
            } ?: return
            activeTaskId.set(picked.first)
            try {
                runAnalysis(picked.second)
            } finally {
                activeTaskId.remove()
                running.remove(picked.first)
            }
        }
    }

    private fun runAnalysis(job: AnalysisJob) {
        if (cancelled()) return
        val song = job.song
        val trackId = song.id
        if (checkedCache[trackId] != true) {
            val indexStart = System.nanoTime()
            val cached = runCatching { restored(trackId) }
                .onFailure { DesktopTrackLog.log("automix: cache read failed for '$trackId': ${it.message}") }
                .getOrNull()
            if (cached?.isUsable == true) {
                DesktopTrackLog.log("automix: cache hit '$trackId' lookup_us=${(System.nanoTime() - indexStart) / 1_000}")
                runCatching { onAnalysed(trackId) }
                return
            }
            checkedCache[trackId] = true
        }
        if (!modelsReady() || cancelled()) return
        if (!DesktopAnalysisRuntime.available) {
            if (warnedNoAnalyser.compareAndSet(false, true)) {
                DesktopTrackLog.log("automix: native analyser unavailable, so nothing will be measured")
            }
            return
        }
        Thread.currentThread().priority =
            if (performance().yieldsToPlayback || Runtime.getRuntime().availableProcessors() <= 4)
                Thread.MIN_PRIORITY else Thread.NORM_PRIORITY
        failed.remove(trackId)
        val timings = DesktopAnalysisTimings()
        val analysis = runCatching {
            val source = timings.measure(AnalysisStage.RESOLVE) { job.stream ?: youTubeOpus(song) }
                ?: return@runCatching null
            analyse(trackId, source, job.seconds, timings)
        }.onFailure {
            if (!cancelled()) DesktopTrackLog.log("analysis of '${song.title}' failed: ${it.message}")
        }.getOrNull()
        if (cancelled() || !modelsReady()) return
        if (analysis == null) {
            DesktopTrackLog.log("automix: analysis did not complete for '$trackId' ${timings.summary()}")
            failed += trackId
            failedAt[trackId] = System.currentTimeMillis()
            return
        }
        runCatching {
            if (persistResult != null) persistResult.invoke(trackId, analysis)
            else store.save(trackId, analysis)
        }.onFailure { DesktopTrackLog.log("automix: could not persist '$trackId': ${it.message}") }
        if (cancelled()) return
        measurements[trackId] = DesktopAnalysisMeasurement(cacheHit = false, durationMs = timings.elapsedMs())
        results[trackId] = analysis
        failedAt.remove(trackId)
        if (analysis.isUsable) checkedCache.remove(trackId)
        else {
            failed += trackId
            failedAt[trackId] = System.currentTimeMillis()
        }
        DesktopTrackLog.log(
            "analysed '${song.title}': ${"%.1f".format(analysis.bpm)} bpm" +
                ", ${analysis.downbeats.size} downbeats" +
                ", key ${analysis.key.ifBlank { "unknown" }} ${timings.summary()}",
        )
        runCatching { onAnalysed(trackId) }
            .onFailure { DesktopTrackLog.log("automix: analysis observer failed for '$trackId': ${it.message}") }
    }

    private fun youTubeOpus(song: SongItem): DesktopStream? = runBlocking {
        if (song.id.startsWith("flac:") || song.id.startsWith("local:")) {
            return@runBlocking null
        }
        withTimeoutOrNull(20_000L) {
            StreamResolver.resolve(song.id).getOrNull()?.toDesktopStream(song.id)
        } ?: run {
            DesktopTrackLog.log("automix: YouTube analysis source timed out for '${song.title}'")
            null
        }
    }

    private fun analyse(
        trackId: String,
        stream: DesktopStream,
        durationSeconds: Double,
        timings: DesktopAnalysisTimings,
    ): TrackAnalysis? {
        val cacheIdentity = stream.rangeCacheIdentity(trackId)
        val features = structuralFeatures(stream, durationSeconds, cacheIdentity, timings) ?: return null
        if (cancelled()) return null
        val span = if (VocalSpectrogram.available) {
            (VocalTracker.FIXED_FRAMES - 2) * VocalSpectrogram.hop / VocalSpectrogram.sampleRate
        } else BeatTracker.WINDOW_SECONDS
        val headEnd = minOf(durationSeconds, 2 * span - WINDOW_OVERLAP_SECONDS)
        val tailStart = max(0.0, durationSeconds - (3 * span - 2 * WINDOW_OVERLAP_SECONDS))
        val regions = ArrayList<Region>()
        for ((from, to) in modelWindows(headEnd, tailStart, durationSeconds, span)) {
            if (cancelled() || !modelsReady()) return null
            analyseRegion(stream, from, to, features, cacheIdentity, timings)?.let(regions::add)
        }
        if (cancelled()) return null
        val all = seamBeats(regions)
        val headSide = beatSide(all, 0.0, headEnd)
        val tailSide = beatSide(all, tailStart, durationSeconds)
        val head = headSide?.toGrid()
        val tail = tailSide?.toGrid()
        val leading = tail ?: head
        val masks = regions.mapNotNull { it.vocalMask }
        val merged = if (features.energyCurve.isEmpty() || masks.isEmpty()) null else {
            val values = DoubleArray(features.energyCurve.size) { NEUTRAL_VOCAL }
            for (source in masks) for (index in values.indices) {
                if (index < source.size && source[index] != NEUTRAL_VOCAL) values[index] = source[index]
            }
            values.toList()
        }
        return TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = trackId,
            duration = durationSeconds,
            contentEndTime = features.contentEndTime.takeIf { it > 0 } ?: durationSeconds,
            bpm = leading?.bpm ?: features.bpm,
            beatInterval = leading?.beatInterval ?: features.beatInterval,
            beatConfidence = leading?.beatConfidence ?: features.beatConfidence,
            downbeats = (head?.downbeats.orEmpty() + tail?.downbeats.orEmpty())
                .ifEmpty { features.downbeats }.distinct().sorted(),
            firstBeat = head?.firstBeat ?: features.firstBeat,
            phraseBoundaries = features.phraseBoundaries,
            key = features.key,
            keyConfidence = features.keyConfidence,
            audibleStartTime = features.audibleStartTime,
            pickupTime = features.pickupTime,
            introEndTime = features.introEndTime,
            outroStartTime = features.outroStartTime,
            mixInTime = features.mixInTime,
            mixOutTime = features.mixOutTime,
            mixInCandidates = features.mixInCandidates,
            mixOutCandidates = features.mixOutCandidates,
            energyCurve = features.energyCurve,
            lowEnergyCurve = features.lowEnergyCurve,
            vocalActivityMask = merged ?: features.vocalActivityMask.map(::heuristicVocalOnModelScale),
            vocalProbability = features.vocalProbability,
            headBeats = headSide,
            tailBeats = tailSide,
            vocalWindows = regions.mapNotNull { it.vocalWindow },
            levelWindows = regions.mapNotNull { it.levelWindow },
        )
    }

    private fun structuralFeatures(
        stream: DesktopStream,
        seconds: Double,
        cacheIdentity: String,
        timings: DesktopAnalysisTimings,
    ): TrackFeatures.Features? {
        val samples = timings.measure(AnalysisStage.STRUCTURE_DECODE) {
            decode(stream, TrackFeatures.sampleRate, cacheIdentity, timings)
        } ?: return null
        return timings.measure(AnalysisStage.FEATURES) { TrackFeatures.analyze(samples, seconds) }
    }

    private class Region(
        val grid: BeatTracker.Grid?,
        val vocalMask: DoubleArray?,
        val seconds: Double,
        val start: Double,
        val vocalWindow: CurveWindow?,
        val levelWindow: CurveWindow?,
    )

    private fun modelInput(region: LoopRegion): FloatArray? {
        val mono = FloatArray(region.left.size) { (region.left[it] + region.right[it]) * 0.5f }
        return MelSpectrogram.resample(mono, 44100.0, MelSpectrogram.sampleRate)
    }

    private fun analyseRegion(
        stream: DesktopStream,
        from: Double,
        to: Double,
        features: TrackFeatures.Features,
        cacheIdentity: String,
        timings: DesktopAnalysisTimings,
    ): Region? {
        val stereo = runCatching {
            timings.measure(AnalysisStage.REGION_DECODE) {
                val override = loopRegion
                if (override != null) override(stream, from, to, 44100, ::cancelled)
                else desktopLoopRegion(stream, from, to, 44100, cacheIdentity, timings::networkRead, ::cancelled)
            }
        }.onFailure {
            if (it is CancellationException) throw it
            DesktopTrackLog.log("automix: optional region [$from, $to] failed: ${it.message}")
        }.getOrNull() ?: return null
        if (stereo.left.size < 44100 || stereo.left.size != stereo.right.size) return null
        val input = timings.measure(AnalysisStage.BEAT_RESAMPLE) { modelInput(stereo) }
        beatsUsed = true
        val grid = runCatching {
            timings.measure(AnalysisStage.BEAT_WINDOW) { input?.let { beats.track(it, offsetSeconds = stereo.start) } }
        }.onFailure {
            if (it is CancellationException) throw it
            DesktopTrackLog.log("automix: optional beat pass failed: ${it.message}")
        }.getOrNull()
        if (cancelled() || !modelsReady()) throw CancellationException("AutoMix analysis cancelled")
        val maxSamples = ((VocalTracker.FIXED_FRAMES - 2) * VocalSpectrogram.hop / VocalSpectrogram.sampleRate * 44100).toInt()
            .coerceAtMost(stereo.left.size)
        vocalsUsed = true
        val vocal = runCatching {
            timings.measure(AnalysisStage.VOCAL_WINDOW) {
                if (!VocalSpectrogram.available || maxSamples <= 0) null else vocals.track(
                    if (maxSamples < stereo.left.size) stereo.left.copyOf(maxSamples) else stereo.left,
                    if (maxSamples < stereo.right.size) stereo.right.copyOf(maxSamples) else stereo.right,
                    44100.0,
                )
            }
        }.onFailure {
            if (it is CancellationException) throw it
            DesktopTrackLog.log("automix: optional vocal pass failed: ${it.message}")
        }.getOrNull()
        val mask = vocal?.let { values ->
            DoubleArray(features.energyCurve.size) { index ->
                val at = ((features.energyCurve[index].time - stereo.start) * VocalSpectrogram.frameRate).toInt()
                if (at in values.indices) values[at].toDouble() else NEUTRAL_VOCAL
            }
        }
        val frame = 4410
        val levels = FloatArray(stereo.left.size / frame) { index ->
            var sum = 0.0
            var n = 0
            for (i in index * frame until (index + 1) * frame step 4) {
                val sample = (stereo.left[i] + stereo.right[i]) * 0.5f
                sum += sample * sample
                n++
            }
            levelFromRms(kotlin.math.sqrt(sum / n)).toFloat()
        }
        return Region(
            grid,
            mask,
            stereo.left.size / 44100.0,
            stereo.start,
            vocal?.let { CurveWindow(stereo.start, VocalSpectrogram.frameRate, it) },
            if (levels.isEmpty()) null else CurveWindow(stereo.start, 10.0, levels),
        )
    }

    private fun modelWindows(headEnd: Double, tailStart: Double, duration: Double, span: Double): List<Pair<Double, Double>> {
        val spans = if (tailStart <= headEnd) {
            listOf(0.0 to duration)
        } else {
            listOf(0.0 to headEnd, tailStart to duration)
        }
        val windows = ArrayList<Pair<Double, Double>>()
        for ((from, to) in spans) {
            val length = to - from
            if (length < 1.0) continue
            if (length <= span) {
                windows += from to to
                continue
            }
            val count = ceil((length - WINDOW_OVERLAP_SECONDS) / (span - WINDOW_OVERLAP_SECONDS) - 1e-6).toInt()
            val stride = (length - span) / (count - 1)
            for (index in 0 until count) {
                val start = from + index * stride
                windows += start to minOf(to, start + span)
            }
        }
        return windows
    }

    private class Beats(val beats: List<Double>, val downbeats: List<Double>, val confidence: Double)

    private fun seamBeats(regions: List<Region>): Beats {
        val graded = regions.filter { it.grid != null }.sortedBy { it.start }
        if (graded.isEmpty()) return Beats(emptyList(), emptyList(), 0.0)
        val beats = ArrayList<Double>()
        val downbeats = ArrayList<Double>()
        var weighted = 0.0
        var count = 0
        for ((index, region) in graded.withIndex()) {
            val grid = region.grid!!
            val previous = graded.getOrNull(index - 1)
            val next = graded.getOrNull(index + 1)
            val from = previous?.let { (it.start + it.seconds + region.start) / 2 }
                ?.takeIf { it > region.start } ?: Double.NEGATIVE_INFINITY
            val until = next?.let { (region.start + region.seconds + it.start) / 2 }
                ?.takeIf { it < region.start + region.seconds } ?: Double.POSITIVE_INFINITY
            val kept = grid.beats.filter { it >= from && it < until }
            beats += kept
            downbeats += grid.downbeats.filter { it >= from && it < until }
            weighted += grid.beatConfidence * kept.size
            count += kept.size
        }
        return Beats(beats.sorted(), downbeats.sorted(), if (count > 0) weighted / count else 0.0)
    }

    private fun beatSide(all: Beats, from: Double, to: Double): BeatSide? {
        val beats = all.beats.filter { it >= from && it <= to }
        val bpm = BeatTracker.tempoFromBeats(beats)
        if (bpm <= 0) return null
        return BeatSide(
            beats = beats,
            downbeats = all.downbeats.filter { it >= from && it <= to },
            bpm = bpm,
            confidence = all.confidence,
        )
    }

    private fun BeatSide.toGrid() = BeatTracker.Grid(
        beats = beats,
        downbeats = downbeats,
        bpm = bpm,
        beatInterval = 60 / bpm,
        firstBeat = beats.first(),
        beatConfidence = confidence,
    )

    private fun decode(
        stream: DesktopStream,
        rate: Double,
        cacheIdentity: String,
        timings: DesktopAnalysisTimings,
    ): FloatArray? {
        val decoder = DesktopAudioDecoder()
        val opened = decoder.open(
            url = stream.url,
            headers = stream.headers,
            requested = DesktopPcmFormat(rate.toInt(), channels = 1, bytesPerSample = 4, isFloat = true),
            windowed = stream.windowedReads,
            transport = stream.transport,
            cacheIdentity = cacheIdentity,
            cancelled = ::cancelled,
            rangeRead = timings::networkRead,
        )
        if (opened.isFailure) {
            val failure = opened.exceptionOrNull()
            DesktopTrackLog.log(
                "automix: could not open ${stream.sourceId ?: "source"} stream " +
                    "(${stream.format.summary}): " +
                    (failure?.message ?: failure?.javaClass?.simpleName ?: "unknown decoder error"),
            )
            decoder.close()
            return null
        }
        return try {
            val out = ArrayList<FloatArray>()
            var total = 0
            while (true) {
                if (cancelled()) return null
                val block = decoder.readSamples() ?: break
                val count = decoder.sampleCount
                if (count <= 0) continue
                out += block.copyOf(count)
                total += count
                if (total > MAX_SAMPLES) break
            }
            if (total == 0) {
                DesktopTrackLog.log(
                    "automix: decoder returned no PCM samples from ${stream.sourceId ?: "source"} " +
                        "(${stream.format.summary})",
                )
                return null
            }
            val samples = FloatArray(total)
            var at = 0
            for (block in out) {
                block.copyInto(samples, at)
                at += block.size
            }
            if (decoder.outputFormat.sampleRate == rate.toInt()) samples else {
                MelSpectrogram.resample(samples, decoder.outputFormat.sampleRate.toDouble(), rate)
            }
        } finally {
            decoder.close()
        }
    }

    private fun modelsReady(): Boolean = models == null || models.state.value == DesktopAutomixModelState.Ready

    fun release() {
        released.set(true)
        pending.clear()
        worker.shutdownNow()
        Thread({
            if (worker.awaitTermination(60, java.util.concurrent.TimeUnit.SECONDS)) {
                if (vocalsUsed) vocals.release()
                if (beatsUsed) beats.release()
            }
        }, "Sonara-Analysis-Cleanup").apply {
            isDaemon = true
            start()
        }
        results.clear()
        measurements.clear()
        checkedCache.clear()
        running.clear()
        failed.clear()
        failedAt.clear()
    }

    internal companion object {
        const val RETRY_AFTER_MS = 60_000L
        private const val MAX_CACHED_ANALYSES = 64
        private const val MAX_CACHED_FAILURES = 256
        private const val NEUTRAL_VOCAL = 0.2
        private const val WINDOW_OVERLAP_SECONDS = 1.0
        const val MAX_SAMPLES = 20 * 60 * 11_025
        const val ANALYSIS_STACK_BYTES = 64L * 1024 * 1024

        private fun <K, V> synchronizedBoundedMap(maxEntries: Int): MutableMap<K, V> =
            Collections.synchronizedMap(
                object : LinkedHashMap<K, V>(16, 0.75f, true) {
                    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
                        size > maxEntries
                },
            )
    }
}

internal data class DesktopAnalysisMeasurement(val cacheHit: Boolean, val durationMs: Long? = null)

private enum class AnalysisStage {
    RESOLVE, NETWORK_READ, STRUCTURE_DECODE, FEATURES, REGION_DECODE, BEAT_RESAMPLE, BEAT_WINDOW, VOCAL_WINDOW,
}

private class DesktopAnalysisTimings {
    private val start = System.nanoTime()
    private val stageNanos = LongArray(AnalysisStage.entries.size)

    inline fun <T> measure(stage: AnalysisStage, action: () -> T): T {
        val started = System.nanoTime()
        return try {
            action()
        } finally {
            stageNanos[stage.ordinal] += System.nanoTime() - started
        }
    }

    fun networkRead(nanos: Long) {
        stageNanos[AnalysisStage.NETWORK_READ.ordinal] += nanos
    }

    fun elapsedMs(): Long = (System.nanoTime() - start) / 1_000_000

    fun summary(): String = AnalysisStage.entries.joinToString(" ", prefix = "total_ms=${elapsedMs()} ") {
        "${it.name.lowercase()}_ms=${stageNanos[it.ordinal] / 1_000_000}"
    }
}
