package com.ozyern.exhale.desktop.automix

import com.ozyern.exhale.desktop.data.AppSettings
import com.ozyern.exhale.desktop.data.DesktopPrefs
import com.ozyern.exhale.desktop.data.Settings
import com.ozyern.exhale.desktop.lyrics.Lyrics
import com.ozyern.exhale.desktop.lyrics.LyricsRepository
import com.ozyern.exhale.desktop.player.AudioEffects
import com.ozyern.exhale.desktop.player.AudioOutput
import com.ozyern.exhale.desktop.player.AudioOutputStatus
import com.ozyern.exhale.desktop.player.ResolvedStream
import com.ozyern.exhale.innertube.models.SongItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Nova's dual-deck FFmpeg + PCM Automix audio engine adapted for Sonara Desktop.
 * Handles beat-matched transitions, ONNX BeatThis & Open-Unmix analysis, Signalsmith
 * Stretch LoopMix rendering, transition filters/echo, and live WASAPI/JavaSound output.
 */
internal class AutomixAudioEngine(
    private val scope: CoroutineScope,
    private val settingsProvider: () -> Settings = { AppSettings.current },
    private val onReady: (SongItem) -> Unit = {},
    private val onTrackEnded: (SongItem) -> Unit = {},
    private val onCrossfaded: (SongItem) -> Unit = {},
    private val onError: (SongItem, Throwable) -> Unit = { _, _ -> },
) {

    companion object {
        const val STATE_IDLE = 1
        const val STATE_BUFFERING = 2
        const val STATE_READY = 3
        const val STATE_ENDED = 4

        private const val BLOCK_FRAMES = 1024
        private const val OUTPUT_CHANNELS = 2
        private const val PRE_OPEN_LEAD_SECONDS = 24.0
        private const val MIX_WAIT_LOG_INTERVAL_MS = 3_000L
        private const val DEFAULT_ANALYSIS_SECONDS = 240.0
    }

    private sealed interface Command {
        data class Select(
            val song: SongItem,
            val stream: DesktopStream,
            val startPositionMs: Long,
            val autoPlay: Boolean,
            val generation: Long,
        ) : Command

        data class Upcoming(
            val song: SongItem,
            val stream: DesktopStream,
            val generation: Long,
        ) : Command

        data class ReplaceCurrent(
            val song: SongItem,
            val stream: DesktopStream,
            val atPositionMs: Long,
            val resumePlaying: Boolean,
            val generation: Long,
        ) : Command

        data object ClearUpcoming : Command
        data class SeekTo(val positionMs: Long) : Command
        data class SetPlaying(val playing: Boolean) : Command
        data class SetVolume(val volume: Float) : Command
        data object SettingsChanged : Command
        data object ReconfigureOutput : Command
        data object Stop : Command
    }

    private class Deck(
        val song: SongItem,
        val stream: DesktopStream,
        val decoder: DesktopAudioDecoder,
        val ahead: DesktopDecodeAhead,
        val durationMs: Long,
        val initialUs: Long,
    ) {
        val sourceRate: Int = decoder.outputFormat.sampleRate.coerceAtLeast(8_000)
        val sourceChannels: Int = decoder.outputFormat.channels.coerceIn(1, 8)
        val format: DesktopPcmFormat = decoder.outputFormat
        val measured: DesktopStreamFormat? = decoder.measuredFormat

        val equalizer = DesktopEqualizer()
        var spatial: DesktopSpatialAudio? = null
        var eightD: DesktopEightDAudio? = null
        var silence: DesktopSilenceSkipper? = null
        var tempo: DesktopAudioSpeed? = null
        var rateConverter: DesktopRateConverter? = null

        val filter = TransitionFilter()
        var echo: DesktopTransitionEcho? = null
        var echoConfiguredForSeconds = -1.0

        var sourcePosUs: Long = initialUs
        var ended: Boolean = false
        var transitionRate: Double = 1.0
        var normalizationLinear: Float = 1f

        private var configuredOutRate = 0
        private var configuredOutChannels = 0
        private var configuredFromRate = 0
        private var residual = FloatArray(0)
        private var residualCount = 0

        fun configureDsp(
            outputRate: Int,
            outputChannels: Int,
            settings: Settings,
            beatTempoMultiplier: Double,
        ) {
            val gainDb = stream.loudnessDb?.let { (-it).coerceIn(-20.0, 0.0) } ?: 0.0
            normalizationLinear = if (settings.normalization && gainDb != 0.0) {
                10.0.pow(gainDb / 20.0).toFloat()
            } else {
                1f
            }

            val baseSpeed = AudioEffects.effectiveSpeed(settings).coerceIn(0.25f, 4.0f)
            val pitchCorrected = AudioEffects.pitchCorrection(settings)

            // Record-speed presets alter pitch together with speed via input sample-rate ratio;
            // normal slider speed preserves pitch via WSOLA (plus any automix beatmatch stretch).
            val rateSpeed = if (pitchCorrected) 1.0 else baseSpeed.toDouble()
            val wsolaSpeed = (if (pitchCorrected) baseSpeed.toDouble() else 1.0) * beatTempoMultiplier
            val effectiveFromRate = (sourceRate * rateSpeed).roundToInt().coerceIn(8_000, 384_000)

            if (configuredOutRate != outputRate || configuredOutChannels != outputChannels) {
                configuredOutRate = outputRate
                configuredOutChannels = outputChannels
                equalizer.configure(outputChannels, outputRate)
                spatial = DesktopSpatialAudio(outputChannels, outputRate)
                eightD = DesktopEightDAudio(outputChannels, outputRate)
                silence = DesktopSilenceSkipper(outputChannels, outputRate)
                tempo = DesktopAudioSpeed(outputChannels, sourceRate)
                echo = DesktopTransitionEcho(outputRate, outputChannels)
                echoConfiguredForSeconds = -1.0
                filter.configure(outputChannels, outputRate)
                rateConverter = if (effectiveFromRate != outputRate) {
                    DesktopRateConverter(effectiveFromRate, outputRate, outputChannels)
                } else {
                    null
                }
                configuredFromRate = effectiveFromRate
            } else if (configuredFromRate != effectiveFromRate) {
                rateConverter = if (effectiveFromRate != outputRate) {
                    DesktopRateConverter(effectiveFromRate, outputRate, outputChannels)
                } else {
                    null
                }
                configuredFromRate = effectiveFromRate
            }

            equalizer.setTuning(settings.equalizerEnabled, settings.equalizerBands)
            spatial?.enabled = settings.spatialAudio != "OFF"
            eightD?.apply {
                enabled = settings.eightD
                rateHz = settings.eightDRate
            }
            silence?.enabled = settings.skipSilence
            tempo?.speed = wsolaSpeed.toFloat().coerceIn(0.5f, 2.0f)
            transitionRate = wsolaSpeed * rateSpeed
        }

        fun updateEcho(seconds: Double) {
            if (seconds <= 0.0) {
                echoConfiguredForSeconds = 0.0
                return
            }
            if (abs(seconds - echoConfiguredForSeconds) > 0.002) {
                echo?.configure(seconds)
                echoConfiguredForSeconds = seconds
            }
        }

        fun readOutputFrames(
            wantedFrames: Int,
            outBuffer: FloatArray,
            allowSilenceSkip: Boolean,
            outputRate: Int,
            outputChannels: Int,
        ): Pair<Int, Long> {
            val wantedSamples = wantedFrames * outputChannels
            var filledSamples = 0
            var totalSkippedUs = 0L

            // Drain any residual samples from the previous decode block first.
            if (residualCount > 0) {
                val take = minOf(wantedSamples, residualCount)
                System.arraycopy(residual, 0, outBuffer, 0, take)
                val left = residualCount - take
                if (left > 0) {
                    System.arraycopy(residual, take, residual, 0, left)
                }
                residualCount = left
                filledSamples += take
            }

            while (filledSamples < wantedSamples && !ended) {
                val chunk = ahead.readSamples()
                if (chunk == null) {
                    // Drain WSOLA tail if any.
                    val drained = tempo?.drain()
                    val drainedCount = tempo?.outputCount ?: 0
                    if (drained != null && drainedCount > 0) {
                        val processed = processPostTempo(drained, drainedCount, outputRate, outputChannels)
                        val procCount = processed.second
                        if (procCount > 0) {
                            filledSamples = appendOrSpill(processed.first, procCount, outBuffer, wantedSamples, filledSamples)
                        }
                    }
                    ended = true
                    break
                }

                val chunkSamples = ahead.sampleCount
                if (chunkSamples <= 0) continue

                // Downmix / upmix source channels to stereo outputChannels in place or scratch.
                val stereo = toOutputChannels(chunk, chunkSamples, sourceChannels, outputChannels)
                val stereoCount = (chunkSamples / sourceChannels) * outputChannels

                val beforeSourcePos = sourcePosUs
                val readFrames = stereoCount / outputChannels
                sourcePosUs = beforeSourcePos + (readFrames * 1_000_000L / sourceRate)

                val skippedStage: FloatArray
                val skippedCount: Int
                val skipper = silence
                if (allowSilenceSkip && skipper != null && skipper.enabled) {
                    val skippedFramesBefore = skipper.skippedFrames
                    skippedStage = skipper.process(stereo, stereoCount)
                    skippedCount = skipper.outputCount
                    val deltaSkipped = skipper.skippedFrames - skippedFramesBefore
                    if (deltaSkipped > 0) {
                        totalSkippedUs += deltaSkipped * 1_000_000L / outputRate
                    }
                } else {
                    skippedStage = stereo
                    skippedCount = stereoCount
                }
                if (skippedCount <= 0) continue

                val tempoStage: FloatArray
                val tempoCount: Int
                val wsola = tempo
                if (wsola != null) {
                    tempoStage = wsola.process(skippedStage, skippedCount)
                    tempoCount = wsola.outputCount
                } else {
                    tempoStage = skippedStage
                    tempoCount = skippedCount
                }
                if (tempoCount <= 0) continue

                val post = processPostTempo(tempoStage, tempoCount, outputRate, outputChannels)
                if (post.second > 0) {
                    filledSamples = appendOrSpill(post.first, post.second, outBuffer, wantedSamples, filledSamples)
                }
            }

            return (filledSamples / outputChannels) to totalSkippedUs
        }

        private var channelScratch = FloatArray(0)
        private fun toOutputChannels(
            src: FloatArray,
            count: Int,
            inCh: Int,
            outCh: Int,
        ): FloatArray {
            if (inCh == outCh) return src
            val frames = count / inCh
            val needed = frames * outCh
            if (channelScratch.size < needed) channelScratch = FloatArray(needed)
            if (inCh == 1 && outCh == 2) {
                for (i in 0 until frames) {
                    val s = src[i]
                    channelScratch[i * 2] = s
                    channelScratch[i * 2 + 1] = s
                }
            } else {
                for (i in 0 until frames) {
                    val base = i * inCh
                    val l = src[base]
                    val r = if (inCh > 1) src[base + 1] else l
                    channelScratch[i * 2] = l
                    channelScratch[i * 2 + 1] = r
                }
            }
            return channelScratch
        }

        private fun processPostTempo(
            input: FloatArray,
            count: Int,
            outputRate: Int,
            outputChannels: Int,
        ): Pair<FloatArray, Int> {
            val resampled: FloatArray
            val resampledCount: Int
            val conv = rateConverter
            if (conv != null && conv.fromRate != conv.toRate) {
                resampled = conv.process(input, count)
                resampledCount = conv.outputCount
            } else {
                resampled = input
                resampledCount = count
            }
            if (resampledCount <= 0) return resampled to 0

            // Work on a mutable copy if we reused an upstream array directly.
            val work = if (resampled === input) input.copyOf(resampledCount) else resampled
            equalizer.process(work, resampledCount)
            spatial?.process(work, resampledCount)
            eightD?.process(work, resampledCount)
            val norm = normalizationLinear
            if (abs(norm - 1f) > 0.001f) {
                for (i in 0 until resampledCount) {
                    work[i] *= norm
                }
            }
            return work to resampledCount
        }

        private fun appendOrSpill(
            src: FloatArray,
            srcCount: Int,
            dst: FloatArray,
            wantedSamples: Int,
            currentFilled: Int,
        ): Int {
            val room = wantedSamples - currentFilled
            val take = minOf(room, srcCount)
            if (take > 0) {
                System.arraycopy(src, 0, dst, currentFilled, take)
            }
            val spill = srcCount - take
            if (spill > 0) {
                val needed = residualCount + spill
                if (residual.size < needed) residual = residual.copyOf(maxOf(needed, residual.size * 2))
                System.arraycopy(src, take, residual, residualCount, spill)
                residualCount += spill
            }
            return currentFilled + take
        }

        fun seek(us: Long): Boolean {
            val ok = ahead.seek(us)
            if (!ok) return false
            sourcePosUs = us
            ended = false
            residualCount = 0
            equalizer.reset()
            spatial?.reset()
            silence?.reset()
            tempo?.reset()
            rateConverter?.reset()
            filter.flush()
            if (echoConfiguredForSeconds > 0.0) echo?.configure(echoConfiguredForSeconds)
            return true
        }

        fun close() {
            runCatching { ahead.close() }
        }
    }

    private class ActiveTransition(
        val outgoing: Deck,
        val incoming: Deck,
        var plan: TransitionPlan,
        var incomingCued: Boolean,
        val isLoopMix: Boolean,
        var loopSession: LoopMixSession? = null,
    ) {
        var mixedFrames: Long = 0L
        var totalFrames: Long = 1L
        var handoffFired: Boolean = false
        var loopFrame: Long = 0L
        var loopEntryTotalFrames: Long = 0L
        var loopCompleted: Boolean = false
        val gains = FloatArray(2)
    }

    private data class LoopPrep(
        val outId: String,
        val inId: String,
        val generation: Long,
        @Volatile var session: LoopMixSession? = null,
        @Volatile var failed: Boolean = false,
    )

    private val commands = LinkedBlockingQueue<Command>()
    private val pumpLock = Object()
    private val released = AtomicBoolean(false)
    private val commandGeneration = AtomicLong(0L)
    private var settingsJob: Job? = null
    private var deviceJob: Job? = null

    private val sink = DesktopAudioSink()
    private val playhead = DesktopPlayhead()
    private var submittedFrames = 0L
    private var volume = 1f

    private var currentDeck: Deck? = null
    private var upcomingSong: SongItem? = null
    private var upcomingStream: DesktopStream? = null
    private var upcomingDeck: Deck? = null
    private var upcomingOpenFailedForId: String? = null
    private var activeTransition: ActiveTransition? = null

    private var pendingPlan: TransitionPlan? = null
    private var plannedOutId: String? = null
    private var plannedInId: String? = null
    private var plannedFadeSeconds: Double = -1.0
    private var plannedPhraseBars: Int = -1
    private var plannedAutomix: Boolean = false

    private val loopExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Sonara-LoopMix-Prep").apply { isDaemon = true }
    }
    @Volatile
    private var pendingLoopPrep: LoopPrep? = null
    private val loopGeneration = AtomicLong(0L)
    private var lastMixWaitLogAt = 0L

    val audioVisual = DesktopAutoMixVisualFeed()

    private val analyzer: DesktopTrackAnalyzer = DesktopTrackAnalyzer(
        performance = { parsePerformanceMode(settingsProvider().automixPerformance) },
        stopped = { released.get() },
        models = DesktopAutomixModels.manager,
        onAnalysed = {
            refreshSmartAnalysisState()
            enqueue(Command.SettingsChanged)
        },
        loopRegion = { stream, searchFrom, searchTo, rate, cancelled ->
            desktopLoopRegion(
                stream = stream,
                from = searchFrom,
                to = searchTo,
                rate = rate,
                cacheIdentity = stream.rangeCacheIdentity(stream.analysisVideoId ?: ""),
                abort = cancelled,
            )
        },
    )

    private val _playbackState = MutableStateFlow(STATE_IDLE)
    val playbackState: StateFlow<Int> = _playbackState.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _currentSong = MutableStateFlow<SongItem?>(null)
    val currentSong: StateFlow<SongItem?> = _currentSong.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _bufferedMs = MutableStateFlow(0L)
    val bufferedMs: StateFlow<Long> = _bufferedMs.asStateFlow()

    private val _transitionWindow = MutableStateFlow<TransitionWindow?>(null)
    val transitionWindow: StateFlow<TransitionWindow?> = _transitionWindow.asStateFlow()

    private val _mixing = MutableStateFlow(false)
    val mixing: StateFlow<Boolean> = _mixing.asStateFlow()

    private val _smartAnalysis = MutableStateFlow(SmartAnalysis())
    val smartAnalysis: StateFlow<SmartAnalysis> = _smartAnalysis.asStateFlow()

    private val _automixDetail = MutableStateFlow<String?>(null)
    val automixDetail: StateFlow<String?> = _automixDetail.asStateFlow()

    private val _smartMixView = MutableStateFlow<MixTransitionView?>(null)
    val smartMixView: StateFlow<MixTransitionView?> = _smartMixView.asStateFlow()

    private val _smartMixProgress = MutableStateFlow(0f)
    val smartMixProgress: StateFlow<Float> = _smartMixProgress.asStateFlow()

    private val _smartMixBlend = MutableStateFlow<MixBlend?>(null)
    val smartMixBlend: StateFlow<MixBlend?> = _smartMixBlend.asStateFlow()

    private val _measuredFormat = MutableStateFlow<DesktopStreamFormat?>(null)
    val measuredFormat: StateFlow<DesktopStreamFormat?> = _measuredFormat.asStateFlow()

    private val _outputFormat = MutableStateFlow<DesktopPcmFormat?>(null)
    val outputFormat: StateFlow<DesktopPcmFormat?> = _outputFormat.asStateFlow()

    private val _outputDevice = MutableStateFlow<String?>(null)
    val outputDevice: StateFlow<String?> = _outputDevice.asStateFlow()

    private var outScratch = FloatArray(BLOCK_FRAMES * OUTPUT_CHANNELS * 4)
    private var inScratch = FloatArray(BLOCK_FRAMES * OUTPUT_CHANNELS * 4)
    private var mixScratch = FloatArray(BLOCK_FRAMES * OUTPUT_CHANNELS * 4)

    private val pumpThread = Thread(::runPump, "Sonara-Audio").apply {
        isDaemon = true
        priority = (Thread.MAX_PRIORITY - 1).coerceAtLeast(Thread.NORM_PRIORITY)
        start()
    }

    init {
        DesktopAnalysisRuntime.ensureStarted()
        DesktopAutomixModels.manager.inspect()

        settingsJob = scope.launch {
            var prev = settingsProvider()
            AppSettings.state.collect { next ->
                val relevant = next.automix != prev.automix ||
                    next.automixPerformance != prev.automixPerformance ||
                    next.automixPhraseBars != prev.automixPhraseBars ||
                    next.crossfadeSeconds != prev.crossfadeSeconds ||
                    next.normalization != prev.normalization ||
                    next.skipSilence != prev.skipSilence ||
                    next.equalizerEnabled != prev.equalizerEnabled ||
                    next.equalizerBands != prev.equalizerBands ||
                    next.spatialAudio != prev.spatialAudio ||
                    next.eightD != prev.eightD ||
                    next.eightDRate != prev.eightDRate ||
                    next.playbackSpeed != prev.playbackSpeed ||
                    next.soundPreset != prev.soundPreset
                prev = next
                if (relevant) enqueue(Command.SettingsChanged)
            }
        }

        deviceJob = scope.launch {
            var lastChange = DesktopAudioDevices.changes.value
            DesktopAudioDevices.changes.collect { change ->
                if (change != lastChange) {
                    lastChange = change
                    enqueue(Command.ReconfigureOutput)
                }
            }
        }
    }

    fun select(song: SongItem, stream: DesktopStream, startPositionMs: Long = 0L, autoPlay: Boolean = true): Long {
        val gen = commandGeneration.incrementAndGet()
        _playbackState.value = STATE_BUFFERING
        enqueue(Command.Select(song, stream, startPositionMs.coerceAtLeast(0L), autoPlay, gen))
        return gen
    }

    fun replaceCurrent(song: SongItem, stream: DesktopStream, atPositionMs: Long, resumePlaying: Boolean) {
        val gen = commandGeneration.get()
        enqueue(Command.ReplaceCurrent(song, stream, atPositionMs.coerceAtLeast(0L), resumePlaying, gen))
    }

    fun prepareNext(song: SongItem?, stream: DesktopStream?) {
        if (song == null || stream == null) {
            enqueue(Command.ClearUpcoming)
            return
        }
        enqueue(Command.Upcoming(song, stream, commandGeneration.get()))
    }

    fun clearUpcoming() {
        enqueue(Command.ClearUpcoming)
    }

    fun play() {
        enqueue(Command.SetPlaying(true))
    }

    fun pause() {
        enqueue(Command.SetPlaying(false))
    }

    fun seekTo(positionMs: Long) {
        enqueue(Command.SeekTo(positionMs.coerceAtLeast(0L)))
    }

    fun setVolume(vol: Float) {
        enqueue(Command.SetVolume(vol.coerceIn(0f, 1f)))
    }

    fun stop() {
        commandGeneration.incrementAndGet()
        enqueue(Command.Stop)
    }

    fun currentPositionMs(): Long {
        if (sink.isOpen && currentDeck != null) {
            val played = sink.framesPlayed()
            return (playhead.peek(played) / 1000L).coerceAtLeast(0L)
        }
        return _positionMs.value
    }

    fun audioOutputs(): List<Pair<String, String>> =
        buildList {
            add("auto" to "System default")
            DesktopAudioDevices.available().forEach { add(it.id to it.name) }
        }

    fun currentAudioOutput(): String =
        DesktopAudioDevices.selected.value.ifBlank { "auto" }

    fun setAudioOutput(id: String) {
        DesktopAudioDevices.select(if (id == "auto") "" else id)
        enqueue(Command.ReconfigureOutput)
    }

    fun close() {
        if (!released.compareAndSet(false, true)) return
        settingsJob?.cancel()
        deviceJob?.cancel()
        analyzer.release()
        loopExecutor.shutdownNow()
        enqueue(Command.Stop)
        synchronized(pumpLock) { pumpLock.notifyAll() }
        runCatching { pumpThread.join(1500) }
        runCatching { sink.close() }
    }

    private fun enqueue(cmd: Command) {
        commands.offer(cmd)
        synchronized(pumpLock) { pumpLock.notifyAll() }
    }

    private fun runPump() {
        while (!released.get()) {
            drainCommands()
            if (released.get()) break

            val active = activeTransition
            val deck = currentDeck
            if (!_isPlaying.value || deck == null) {
                updatePositionAndBuffer()
                synchronized(pumpLock) {
                    if (commands.isEmpty() && !released.get()) {
                        runCatching { pumpLock.wait(80) }
                    }
                }
                continue
            }

            if (active != null) {
                pumpTransition(active)
            } else {
                pumpSingleDeck(deck)
            }
        }
    }

    private fun drainCommands() {
        while (true) {
            val cmd = commands.poll() ?: break
            handleCommand(cmd)
        }
    }

    private fun handleCommand(cmd: Command) {
        when (cmd) {
            is Command.Select -> handleSelect(cmd)
            is Command.ReplaceCurrent -> handleReplaceCurrent(cmd)
            is Command.Upcoming -> handleUpcoming(cmd)
            Command.ClearUpcoming -> {
                clearUpcomingInternal()
                refreshTransitionPlan(force = true)
            }
            is Command.SeekTo -> handleSeek(cmd.positionMs)
            is Command.SetPlaying -> handleSetPlaying(cmd.playing)
            is Command.SetVolume -> {
                volume = cmd.volume
                sink.gain = volume
            }
            Command.SettingsChanged -> {
                val settings = settingsProvider()
                currentDeck?.configureDsp(sink.format.sampleRate, OUTPUT_CHANNELS, settings, 1.0)
                upcomingDeck?.configureDsp(sink.format.sampleRate, OUTPUT_CHANNELS, settings, 1.0)
                activeTransition?.outgoing?.configureDsp(sink.format.sampleRate, OUTPUT_CHANNELS, settings, 1.0)
                activeTransition?.incoming?.configureDsp(
                    sink.format.sampleRate,
                    OUTPUT_CHANNELS,
                    settings,
                    activeTransition?.plan?.incomingPlaybackRate ?: 1.0,
                )
                currentDeck?.let { deck ->
                    val played = sink.framesPlayed()
                    playhead.change(played, 1_000_000.0 * deck.transitionRate / sink.format.sampleRate.coerceAtLeast(1))
                }
                refreshTransitionPlan(force = true)
            }
            Command.ReconfigureOutput -> handleReconfigureOutput()
            Command.Stop -> handleStop()
        }
    }

    private fun handleSelect(cmd: Command.Select) {
        if (cmd.generation < commandGeneration.get()) return
        cancelTransitionAndResetVisuals()
        clearUpcomingInternal()
        currentDeck?.close()
        currentDeck = null

        val opened = openDeck(cmd.song, cmd.stream, cmd.startPositionMs * 1000L)
        if (opened.isFailure) {
            val err = opened.exceptionOrNull() ?: IllegalStateException("Failed to open stream")
            DesktopTrackLog.log("select failed for ${cmd.song.title}: ${err.message}")
            _playbackState.value = STATE_IDLE
            _isPlaying.value = false
            onError(cmd.song, err)
            return
        }

        val deck = opened.getOrThrow()
        ensureSinkOpenFor(deck.sourceRate)
        val settings = settingsProvider()
        deck.configureDsp(sink.format.sampleRate, OUTPUT_CHANNELS, settings, 1.0)

        currentDeck = deck
        _currentSong.value = deck.song
        _durationMs.value = deck.durationMs
        _positionMs.value = cmd.startPositionMs
        _measuredFormat.value = deck.measured
        _outputFormat.value = sink.format
        _outputDevice.value = sink.deviceName
        publishAudioOutputStatus(deck)

        sink.flush()
        submittedFrames = sink.framesPlayed()
        playhead.reset(
            submittedFrames,
            cmd.startPositionMs * 1000L,
            1_000_000.0 * deck.transitionRate / sink.format.sampleRate.coerceAtLeast(1),
        )
        sink.gain = volume
        if (cmd.autoPlay) {
            sink.resume()
        } else {
            sink.pause()
        }
        _isPlaying.value = cmd.autoPlay
        _playbackState.value = STATE_READY
        onReady(deck.song)

        val durationSec = deck.durationMs / 1000.0
        analyzer.focusOn(deck.song.id, upcomingSong?.id)
        analyzer.request(deck.song, deck.stream, if (durationSec > 0) durationSec else DEFAULT_ANALYSIS_SECONDS)
        refreshSmartAnalysisState()
        refreshTransitionPlan(force = true)
    }

    private fun handleReplaceCurrent(cmd: Command.ReplaceCurrent) {
        if (cmd.generation < commandGeneration.get()) return
        val existing = currentDeck
        if (existing != null && existing.song.id == cmd.song.id) {
            val reopened = openDeck(cmd.song, cmd.stream, cmd.atPositionMs * 1000L)
            if (reopened.isSuccess) {
                val newDeck = reopened.getOrThrow()
                ensureSinkOpenFor(newDeck.sourceRate)
                newDeck.configureDsp(sink.format.sampleRate, OUTPUT_CHANNELS, settingsProvider(), 1.0)
                existing.close()
                currentDeck = newDeck
                _measuredFormat.value = newDeck.measured
                publishAudioOutputStatus(newDeck)
                sink.flush()
                submittedFrames = sink.framesPlayed()
                playhead.reset(
                    submittedFrames,
                    cmd.atPositionMs * 1000L,
                    1_000_000.0 * newDeck.transitionRate / sink.format.sampleRate.coerceAtLeast(1),
                )
                if (cmd.resumePlaying) sink.resume() else sink.pause()
                _isPlaying.value = cmd.resumePlaying
                analyzer.request(newDeck.song, newDeck.stream, (newDeck.durationMs / 1000.0).takeIf { it > 0 } ?: DEFAULT_ANALYSIS_SECONDS)
                refreshTransitionPlan(force = true)
            }
        }
    }

    private fun handleUpcoming(cmd: Command.Upcoming) {
        if (cmd.generation < commandGeneration.get()) return
        if (upcomingSong?.id == cmd.song.id && upcomingStream?.url == cmd.stream.url) return
        upcomingDeck?.close()
        upcomingDeck = null
        upcomingOpenFailedForId = null
        upcomingSong = cmd.song
        upcomingStream = cmd.stream

        analyzer.focusOn(currentDeck?.song?.id, cmd.song.id)
        val durSec = (cmd.song.duration ?: 0).takeIf { it > 0 }?.toDouble() ?: DEFAULT_ANALYSIS_SECONDS
        analyzer.request(cmd.song, cmd.stream, durSec)
        refreshSmartAnalysisState()
        refreshTransitionPlan(force = true)
    }

    private fun handleSeek(positionMs: Long) {
        val active = activeTransition
        val deck = if (active != null) {
            val target = if (active.handoffFired) active.incoming else active.outgoing
            cancelTransitionAndResetVisuals(keepDeck = target)
            target
        } else {
            currentDeck
        } ?: return

        val us = positionMs * 1000L
        sink.flush()
        if (!deck.seek(us)) {
            val reopened = openDeck(deck.song, deck.stream, us)
            if (reopened.isSuccess) {
                val replacement = reopened.getOrThrow()
                replacement.configureDsp(sink.format.sampleRate, OUTPUT_CHANNELS, settingsProvider(), 1.0)
                deck.close()
                currentDeck = replacement
            }
        }
        submittedFrames = sink.framesPlayed()
        playhead.reset(
            submittedFrames,
            us,
            1_000_000.0 * (currentDeck?.transitionRate ?: 1.0) / sink.format.sampleRate.coerceAtLeast(1),
        )
        _positionMs.value = positionMs
        if (_isPlaying.value) sink.resume() else sink.pause()
        refreshTransitionPlan(force = true)
    }

    private fun handleSetPlaying(playing: Boolean) {
        if (currentDeck == null) {
            _isPlaying.value = false
            return
        }
        if (playing == _isPlaying.value) return
        _isPlaying.value = playing
        if (playing) {
            sink.resume()
            if (_playbackState.value == STATE_ENDED) {
                _playbackState.value = STATE_READY
            }
        } else {
            sink.pause()
        }
        updateBlendVisualState()
    }

    private fun handleReconfigureOutput() {
        val deck = currentDeck ?: return
        val resumePosUs = currentPositionMs() * 1000L
        val wasPlaying = _isPlaying.value
        val active = activeTransition
        if (active != null) {
            cancelTransitionAndResetVisuals(keepDeck = if (active.handoffFired) active.incoming else active.outgoing)
        }
        runCatching { sink.close() }
        ensureSinkOpenFor(deck.sourceRate)
        currentDeck?.configureDsp(sink.format.sampleRate, OUTPUT_CHANNELS, settingsProvider(), 1.0)
        submittedFrames = sink.framesPlayed()
        playhead.reset(
            submittedFrames,
            resumePosUs,
            1_000_000.0 * (currentDeck?.transitionRate ?: 1.0) / sink.format.sampleRate.coerceAtLeast(1),
        )
        sink.gain = volume
        _outputFormat.value = sink.format
        _outputDevice.value = sink.deviceName
        publishAudioOutputStatus(deck)
        if (wasPlaying) sink.resume() else sink.pause()
    }

    private fun handleStop() {
        cancelTransitionAndResetVisuals()
        clearUpcomingInternal()
        currentDeck?.close()
        currentDeck = null
        sink.flush()
        sink.pause()
        _isPlaying.value = false
        _playbackState.value = STATE_IDLE
        _currentSong.value = null
        _positionMs.value = 0L
        _durationMs.value = 0L
        _bufferedMs.value = 0L
        _transitionWindow.value = null
        _mixing.value = false
        _automixDetail.value = null
        _smartMixView.value = null
        _smartMixProgress.value = 0f
        _smartMixBlend.value = null
        audioVisual.cancel()
        AudioOutputStatus.publish(null)
    }

    private fun openDeck(song: SongItem, stream: DesktopStream, startUs: Long): Result<Deck> = runCatching {
        val decoder = DesktopAudioDecoder()
        val reqRate = stream.sampleRate ?: stream.format.sampleRateHz ?: 48_000
        val requested = DesktopPcmFormat(
            sampleRate = reqRate.coerceIn(44_100, 192_000),
            channels = OUTPUT_CHANNELS,
            bytesPerSample = 4,
            isFloat = true,
        )
        decoder.open(
            url = stream.url,
            headers = stream.headers,
            requested = requested,
            windowed = stream.windowedReads,
            transport = stream.transport,
            cacheIdentity = stream.rangeCacheIdentity(song.id),
            cancelled = { released.get() },
        ).getOrThrow()

        if (startUs > 10_000L) {
            decoder.seek(startUs)
        }
        val ahead = DesktopDecodeAhead(
            source = decoder,
            outputFormat = decoder.outputFormat,
            durationUs = decoder.durationUs,
            measuredFormat = decoder.measuredFormat,
            name = "Sonara-Decode-${song.id.take(8)}",
        )
        val durationMs = maxOf(
            (decoder.durationUs ?: 0L) / 1000L,
            (song.duration ?: 0) * 1000L,
        )
        Deck(song, stream, decoder, ahead, durationMs, startUs)
    }

    private fun ensureSinkOpenFor(sourceRate: Int) {
        val targetRate = sourceRate.coerceIn(44_100, 192_000)
        val selection = DesktopAudioDevices.selected.value
        if (sink.isOpen && sink.isUsingSelection(selection) && sink.format.sampleRate == targetRate) {
            return
        }
        val requested = DesktopPcmFormat(
            sampleRate = targetRate,
            channels = OUTPUT_CHANNELS,
            bytesPerSample = 4,
            isFloat = true,
        )
        val opened = sink.open(requested).getOrElse { err ->
            DesktopTrackLog.log("sink open(${targetRate}Hz) failed: ${err.message}, retrying 48kHz")
            sink.open(DesktopPcmFormat(48_000, OUTPUT_CHANNELS, 4, isFloat = true)).getOrThrow()
        }
        sink.gain = volume
        _outputFormat.value = opened
        _outputDevice.value = sink.deviceName
    }

    private fun publishAudioOutputStatus(deck: Deck) {
        val sinkFmt = sink.format
        AudioOutputStatus.publish(
            AudioOutput(
                channels = sinkFmt.channels,
                sampleRate = sinkFmt.sampleRate,
                codec = deck.measured?.codec ?: deck.stream.format.codec,
                driver = if (DesktopPlatform.isWindows) "WASAPI" else "JavaSound",
                exclusive = false,
            ),
        )
    }

    private fun ensureUpcomingDeckPreopened(currentSec: Double) {
        val uSong = upcomingSong ?: return
        val uStream = upcomingStream ?: return
        if (upcomingDeck != null || upcomingOpenFailedForId == uSong.id) return
        val deck = currentDeck ?: return
        val durSec = deck.durationMs / 1000.0
        val plan = pendingPlan
        val preOpenAt = if (plan != null && !plan.blocked && plan.transitionStart > 0) {
            maxOf(0.0, plan.transitionStart - PRE_OPEN_LEAD_SECONDS)
        } else if (durSec > 0) {
            maxOf(0.0, durSec - PRE_OPEN_LEAD_SECONDS)
        } else {
            0.0
        }
        if (currentSec < preOpenAt) return

        val cueUs = ((plan?.incomingCueTime ?: 0.0).coerceAtLeast(0.0) * 1_000_000.0).toLong()
        val res = openDeck(uSong, uStream, cueUs)
        if (res.isSuccess) {
            val opened = res.getOrThrow()
            opened.configureDsp(
                sink.format.sampleRate,
                OUTPUT_CHANNELS,
                settingsProvider(),
                if (plan?.phaseLock == true) plan.incomingPlaybackRate else 1.0,
            )
            upcomingDeck = opened
            DesktopTrackLog.log("pre-opened upcoming: ${uSong.title} at ${"%.2f".format(Locale.US, cueUs / 1_000_000.0)}s")
            maybePrepareLoopMixAsync(deck, opened)
        } else {
            upcomingOpenFailedForId = uSong.id
            DesktopTrackLog.log("pre-open failed for ${uSong.title}: ${res.exceptionOrNull()?.message}")
        }
    }

    private fun maybePrepareLoopMixAsync(outDeck: Deck, inDeck: Deck) {
        val settings = settingsProvider()
        if (!settings.automix || !LoopMixRenderer.available) return
        val outId = outDeck.song.id
        val inId = inDeck.song.id
        val existing = pendingLoopPrep
        if (existing != null && existing.outId == outId && existing.inId == inId) return

        val outAnalysis = analyzer.analysisFor(outId)
        val inAnalysis = analyzer.analysisFor(inId)
        if (!outAnalysis.isUsable || !inAnalysis.isUsable || outAnalysis.tailBeats == null || inAnalysis.headBeats == null) return

        val outDur = outDeck.durationMs / 1000.0
        val inDur = inDeck.durationMs / 1000.0
        if (outDur <= 15.0 || inDur <= 25.0) return

        val prepGen = loopGeneration.incrementAndGet()
        val prep = LoopPrep(outId, inId, prepGen)
        pendingLoopPrep = prep

        val outSong = outDeck.song
        val inSong = inDeck.song
        val outStream = outDeck.stream
        val inStream = inDeck.stream
        val sampleRate = sink.format.sampleRate
        val inLevel = inDeck.normalizationLinear / outDeck.normalizationLinear.coerceAtLeast(0.01f)
        val earliestOutSec = (outDeck.sourcePosUs / 1_000_000.0) + 6.0

        loopExecutor.execute {
            if (released.get() || prepGen != loopGeneration.get()) return@execute
            try {
                val sungOut = resolveSungSpans(outSong, outDur)
                val sungIn = resolveSungSpans(inSong, inDur)
                val why = StringBuilder()
                val loopPlan = LoopMix.plan(
                    out = outAnalysis,
                    outDuration = outDur,
                    inn = inAnalysis,
                    inDuration = inDur,
                    earliestOutSec = earliestOutSec,
                    sungOut = sungOut,
                    sungIn = sungIn,
                    outVideo = false,
                    inVideo = false,
                    why = why,
                )
                if (loopPlan == null) {
                    DesktopTrackLog.log("LoopMix skipped (${outSong.title} -> ${inSong.title}): $why")
                    prep.failed = true
                    return@execute
                }
                if (prepGen != loopGeneration.get() || released.get()) return@execute

                val session = LoopMixSession.build(
                    plan = loopPlan,
                    outId = outId,
                    inId = inId,
                    sampleRate = sampleRate,
                    inLevel = inLevel.coerceIn(0.25f, 1.5f),
                ) { side, from, to ->
                    val s = if (side == LoopMix.Side.OUT) outStream else inStream
                    decodeLoopRegion(s, from.coerceAtLeast(0.0), to, sampleRate)
                }
                if (session == null || prepGen != loopGeneration.get() || released.get()) {
                    session?.close()
                    prep.failed = true
                    return@execute
                }
                prep.session = session
                DesktopTrackLog.log(
                    "LoopMix ready: ${outSong.title} (${"%.1f".format(Locale.US, loopPlan.out.bpm)} BPM, ${loopPlan.out.bars}b) " +
                        "-> ${inSong.title} (${"%.1f".format(Locale.US, loopPlan.inn.bpm)} BPM, ${loopPlan.inn.bars}b, ${loopPlan.totalBars}b mix)",
                )
                enqueue(Command.SettingsChanged)
            } catch (t: Throwable) {
                DesktopTrackLog.log("LoopMix build error: ${t.message}")
                prep.failed = true
            }
        }
    }

    private fun resolveSungSpans(song: SongItem, durationSec: Double): List<LoopMix.Span>? {
        val lyrics = runBlocking {
            withTimeoutOrNull(1_500L) {
                LyricsRepository.lyricsFor(song, durationSec.roundToInt().coerceAtLeast(1))
            }
        } ?: return null
        val synced = lyrics as? Lyrics.Synced ?: return null
        return LoopMix.sungSpans(
            synced.lines.map { line ->
                LoopMix.Line(
                    timeMs = line.timeMs,
                    endMs = line.words.lastOrNull()?.endMs,
                    blank = line.text.isBlank(),
                )
            },
        )
    }

    private fun decodeLoopRegion(
        stream: DesktopStream,
        fromSec: Double,
        toSec: Double,
        sampleRate: Int,
    ): LoopRegion? {
        val decoder = DesktopAudioDecoder()
        return try {
            decoder.open(
                url = stream.url,
                headers = stream.headers,
                requested = DesktopPcmFormat(sampleRate, 2, 4, isFloat = true),
                windowed = stream.windowedReads,
                transport = stream.transport,
                cancelled = { released.get() },
            ).getOrNull() ?: return null
            if (!decoder.seek((fromSec * 1_000_000.0).toLong())) return null
            val actualStart = decoder.positionUs / 1_000_000.0
            val expectedFrames = (((toSec - actualStart) * sampleRate).roundToInt() + sampleRate / 2).coerceAtLeast(0)
            val left = ArrayList<Float>(expectedFrames)
            val right = ArrayList<Float>(expectedFrames)
            while (!released.get()) {
                val curSec = decoder.positionUs / 1_000_000.0
                if (curSec >= toSec + 0.05) break
                val samples = decoder.readSamples() ?: break
                val count = decoder.sampleCount
                var i = 0
                while (i + 1 < count) {
                    left.add(samples[i])
                    right.add(samples[i + 1])
                    i += 2
                }
            }
            if (left.isEmpty()) null else LoopRegion(left.toFloatArray(), right.toFloatArray(), actualStart)
        } finally {
            runCatching { decoder.close() }
        }
    }

    private fun refreshTransitionPlan(force: Boolean = false) {
        val out = currentDeck
        val uSong = upcomingSong
        val settings = settingsProvider()
        if (out == null || uSong == null) {
            pendingPlan = null
            _transitionWindow.value = null
            _automixDetail.value = if (settings.automix) "Automix ready" else null
            return
        }
        val fadeSec = configuredFadeSeconds(settings)
        val phraseBars = settings.automixPhraseBars
        if (!force &&
            out.song.id == plannedOutId &&
            uSong.id == plannedInId &&
            fadeSec == plannedFadeSeconds &&
            phraseBars == plannedPhraseBars &&
            settings.automix == plannedAutomix
        ) {
            return
        }

        val outDurationSec = out.durationMs / 1000.0
        val uDurSec = ((upcomingDeck?.durationMs ?: ((uSong.duration ?: 0) * 1000L)) / 1000.0)
        if (outDurationSec <= 1.0 || fadeSec <= 0.0) {
            pendingPlan = TransitionPlan(transitionStyle = TransitionStyle.GAPLESS, blocked = true)
            _transitionWindow.value = null
            _automixDetail.value = null
            plannedOutId = out.song.id
            plannedInId = uSong.id
            plannedFadeSeconds = fadeSec
            plannedPhraseBars = phraseBars
            plannedAutomix = settings.automix
            return
        }

        val outAnalysis = if (settings.automix) analyzer.playbackAnalysisFor(out.song.id) else TrackAnalysis()
        val inAnalysis = if (settings.automix) analyzer.playbackAnalysisFor(uSong.id) else TrackAnalysis()
        val currentSec = out.sourcePosUs / 1_000_000.0
        val outInfo = out.song.transitionInfo(out.durationMs)
        val inInfo = uSong.transitionInfo((uDurSec * 1000.0).toLong())
        val albumSeq = out.song.album?.id != null && out.song.album?.id == uSong.album?.id

        val plan = planTransition(
            analysis = outAnalysis,
            nextAnalysis = inAnalysis,
            currentTrack = outInfo,
            nextTrack = inInfo,
            currentTime = currentSec,
            duration = outDurationSec,
            fadeSeconds = fadeSec,
            minFadeSeconds = 1.0,
            mode = if (settings.automix) CrossfadeMode.SMART else CrossfadeMode.STANDARD,
            albumSequential = albumSeq,
            advanced = settings.automix,
            phraseBars = phraseBars,
            mixWindow = settings.automix,
        )

        pendingPlan = plan
        plannedOutId = out.song.id
        plannedInId = uSong.id
        plannedFadeSeconds = fadeSec
        plannedPhraseBars = phraseBars
        plannedAutomix = settings.automix

        if (!plan.blocked && plan.fadeSeconds > 0 && outDurationSec > 0 && plan.transitionEnd > plan.transitionStart) {
            _transitionWindow.value = TransitionWindow(
                start = (plan.transitionStart / outDurationSec).toFloat().coerceIn(0f, 1f),
                end = (plan.transitionEnd / outDurationSec).toFloat().coerceIn(0f, 1f),
            )
            _automixDetail.value = formatAutomixDetail(plan, outAnalysis, inAnalysis)
        } else {
            _transitionWindow.value = null
            _automixDetail.value = if (settings.automix) plan.reason.ifBlank { "Automix analysed" } else null
        }
        refreshSmartAnalysisState()
    }

    private fun configuredFadeSeconds(settings: Settings): Double =
        if (settings.automix) {
            when (settings.automixPerformance) {
                "EFFICIENT" -> 6.0
                "PERFORMANCE" -> 10.0
                else -> 8.0
            }
        } else {
            settings.crossfadeSeconds.toDouble().coerceIn(0.0, 12.0)
        }

    private fun formatAutomixDetail(
        plan: TransitionPlan,
        outAnalysis: TrackAnalysis,
        inAnalysis: TrackAnalysis,
    ): String {
        val loopReady = pendingLoopPrep?.session != null &&
            pendingLoopPrep?.outId == outAnalysis.trackId &&
            pendingLoopPrep?.inId == inAnalysis.trackId
        val styleLabel = when {
            loopReady -> "LoopMix"
            plan.transitionStyle == TransitionStyle.DJ_BLEND -> "Beat Blend"
            plan.transitionStyle == TransitionStyle.DJ_FILTER -> "Filter Mix"
            plan.transitionStyle == TransitionStyle.GAPLESS -> "Gapless"
            else -> "Crossfade"
        }
        val bpmText = if (plan.outgoingBpm > 0 && plan.incomingBpm > 0) {
            "${plan.outgoingBpm.roundToInt()}→${plan.incomingBpm.roundToInt()} BPM"
        } else {
            null
        }
        val durText = "${"%.1f".format(Locale.US, plan.fadeSeconds)}s"
        return listOfNotNull(styleLabel, bpmText, durText).joinToString(" · ")
    }

    private fun pumpSingleDeck(deck: Deck) {
        val outRate = sink.format.sampleRate
        val currentSec = deck.sourcePosUs / 1_000_000.0
        ensureUpcomingDeckPreopened(currentSec)
        refreshTransitionPlan(force = false)

        // Check LoopMix handoff trigger first.
        val prep = pendingLoopPrep
        val loopSess = prep?.session
        if (loopSess != null &&
            prep.outId == deck.song.id &&
            prep.inId == upcomingDeck?.song?.id &&
            currentSec >= loopSess.plan.out.loopStart - LoopMix.HANDOVER_SEC
        ) {
            startLoopTransition(deck, upcomingDeck!!, loopSess)
            pendingLoopPrep = null
            return
        }

        // Check standard/beat-aware transition trigger.
        val plan = pendingPlan
        val uDeck = upcomingDeck
        val preOpenReady = uDeck != null && plan != null && !plan.blocked && plan.fadeSeconds > 0
        if (preOpenReady && plan != null && uDeck != null) {
            val blockEndSec = currentSec + (BLOCK_FRAMES.toDouble() / outRate) * deck.transitionRate
            if (blockEndSec >= plan.transitionStart - 0.002) {
                val prefixFrames = transitionPrefixFrames(
                    plan = plan,
                    renderPositionUs = deck.sourcePosUs,
                    blockFrames = BLOCK_FRAMES,
                    sampleRate = outRate,
                    sourceRate = deck.transitionRate,
                )
                if (prefixFrames != null && prefixFrames > 0) {
                    val (written, skippedUs) = deck.readOutputFrames(
                        wantedFrames = prefixFrames,
                        outBuffer = outScratch,
                        allowSilenceSkip = true,
                        outputRate = outRate,
                        outputChannels = OUTPUT_CHANNELS,
                    )
                    if (written > 0) {
                        writeToSink(outScratch, written, skippedUs, deck.transitionRate, outRate)
                    }
                }
                startRegularTransition(deck, uDeck, plan)
                return
            }
        } else if (upcomingSong != null && plan != null && !plan.blocked && currentSec >= plan.transitionStart) {
            val now = System.currentTimeMillis()
            if (now - lastMixWaitLogAt >= MIX_WAIT_LOG_INTERVAL_MS) {
                lastMixWaitLogAt = now
                DesktopTrackLog.log("waiting for upcoming decoder to open for ${upcomingSong?.title}")
            }
        }

        val (frames, skippedUs) = deck.readOutputFrames(
            wantedFrames = BLOCK_FRAMES,
            outBuffer = outScratch,
            allowSilenceSkip = true,
            outputRate = outRate,
            outputChannels = OUTPUT_CHANNELS,
        )
        if (frames > 0) {
            writeToSink(outScratch, frames, skippedUs, deck.transitionRate, outRate)
        }
        updatePositionAndBuffer()

        if (deck.ended) {
            val next = upcomingDeck
            if (next != null) {
                // Gapless fallback: promote upcoming without reopening sink!
                promoteNextGapless(deck, next)
            } else {
                val endedSong = deck.song
                sink.drain()
                _isPlaying.value = false
                _playbackState.value = STATE_ENDED
                _positionMs.value = deck.durationMs
                onTrackEnded(endedSong)
            }
        }
    }

    private fun startLoopTransition(outDeck: Deck, inDeck: Deck, session: LoopMixSession) {
        upcomingDeck = null
        upcomingSong = null
        upcomingStream = null
        val outRate = sink.format.sampleRate
        val handoverFrames = (LoopMix.HANDOVER_SEC * outRate).roundToLong().coerceAtLeast(1L)
        // Warm Signalsmith Stretch from firstFrame() up to the handover entry point.
        var warmup = session.renderer.firstFrame()
        while (warmup < -handoverFrames) {
            val step = minOf(BLOCK_FRAMES.toLong(), -handoverFrames - warmup).toInt()
            session.renderer.render(warmup, mixScratch, 0, step)
            warmup += step
        }
        val totalFrames = ((session.clock.elementAt + LoopMix.HANDOVER_SEC) * outRate).roundToLong().coerceAtLeast(handoverFrames + 1L)
        val transition = ActiveTransition(
            outgoing = outDeck,
            incoming = inDeck,
            plan = pendingPlan ?: TransitionPlan(transitionStyle = TransitionStyle.DJ_BLEND, fadeSeconds = session.clock.releaseAt),
            incomingCued = true,
            isLoopMix = true,
            loopSession = session,
        ).apply {
            loopFrame = -handoverFrames
            loopEntryTotalFrames = handoverFrames
            this.totalFrames = totalFrames
        }
        activeTransition = transition
        _mixing.value = true
        _smartMixProgress.value = 0f
        audioVisual.arm(outDeck.song, inDeck.song)
        audioVisual.begin(submittedFrames, session.clock.handoffAt, session.clock.releaseAt, outRate)
        updateBlendVisualState()
        DesktopTrackLog.log("started LoopMix transition: ${outDeck.song.title} -> ${inDeck.song.title}")
    }

    private fun startRegularTransition(outDeck: Deck, inDeck: Deck, initialPlan: TransitionPlan) {
        upcomingDeck = null
        upcomingSong = null
        upcomingStream = null
        val renderSec = outDeck.sourcePosUs / 1_000_000.0
        val effectivePlan = if (renderSec > initialPlan.transitionStart + 0.15) {
            lateTransitionFallback(initialPlan, renderSec)
        } else {
            initialPlan
        }
        val outRate = sink.format.sampleRate
        val settings = settingsProvider()
        val rateMult = if (effectivePlan.phaseLock) effectivePlan.incomingPlaybackRate else 1.0
        inDeck.configureDsp(outRate, OUTPUT_CHANNELS, settings, rateMult)
        outDeck.filter.configure(OUTPUT_CHANNELS, outRate)
        inDeck.filter.configure(OUTPUT_CHANNELS, outRate)
        outDeck.filter.open()
        inDeck.filter.open()
        outDeck.updateEcho(effectivePlan.echoSeconds)

        if (abs(inDeck.sourcePosUs / 1_000_000.0 - effectivePlan.incomingCueTime) > 0.12) {
            inDeck.seek((effectivePlan.incomingCueTime * 1_000_000.0).toLong())
        }

        val fadeFrames = (effectivePlan.fadeSeconds * outRate).roundToLong().coerceAtLeast(1L)
        val transition = ActiveTransition(
            outgoing = outDeck,
            incoming = inDeck,
            plan = effectivePlan,
            incomingCued = true,
            isLoopMix = false,
        ).apply {
            totalFrames = fadeFrames
        }
        activeTransition = transition
        _mixing.value = true
        _smartMixProgress.value = 0f
        audioVisual.arm(outDeck.song, inDeck.song)
        val swapSec = DesktopTransitionRide.handoffAt(effectivePlan) * effectivePlan.fadeSeconds
        audioVisual.begin(submittedFrames, swapSec, effectivePlan.fadeSeconds, outRate)
        updateBlendVisualState()
        DesktopTrackLog.log(
            "started ${effectivePlan.transitionStyle} transition (${"%.2f".format(Locale.US, effectivePlan.fadeSeconds)}s): " +
                "${outDeck.song.title} -> ${inDeck.song.title}",
        )
    }

    private fun pumpTransition(tr: ActiveTransition) {
        if (tr.isLoopMix) {
            pumpLoopTransition(tr)
            return
        }

        val outRate = sink.format.sampleRate
        val outDeck = tr.outgoing
        val inDeck = tr.incoming
        val plan = tr.plan

        val remainingFrames = (tr.totalFrames - tr.mixedFrames).coerceAtLeast(1L)
        val wantFrames = minOf(BLOCK_FRAMES.toLong(), remainingFrames).toInt()

        val (outRead, _) = outDeck.readOutputFrames(wantFrames, outScratch, allowSilenceSkip = false, outRate, OUTPUT_CHANNELS)
        val (inRead, _) = inDeck.readOutputFrames(wantFrames, inScratch, allowSilenceSkip = false, outRate, OUTPUT_CHANNELS)
        val frames = maxOf(outRead, inRead)
        if (frames <= 0) {
            finishTransition(tr)
            return
        }
        if (outRead < frames) outScratch.fill(0f, outRead * OUTPUT_CHANNELS, frames * OUTPUT_CHANNELS)
        if (inRead < frames) inScratch.fill(0f, inRead * OUTPUT_CHANNELS, frames * OUTPUT_CHANNELS)

        val progress = ((tr.mixedFrames + frames * 0.5f) / tr.totalFrames.toFloat()).coerceIn(0f, 1f)
        DesktopTransitionRide.gains(plan, progress, tr.gains)
        DesktopTransitionRide.aim(plan, progress, outDeck.filter, inDeck.filter)
        outDeck.filter.advance()
        inDeck.filter.advance()

        val outGain = tr.gains[0]
        val inGain = tr.gains[1]
        val headroom = overlapHeadroom(outGain, inGain)
        val useEcho = plan.echoSeconds > 0.0 && progress >= DesktopTransitionRide.echoFrom(plan)
        val echoSend = if (useEcho) DesktopTransitionRide.echoLevel(plan, progress) else 0f
        val echoDry = if (useEcho && progress >= DesktopTransitionRide.echoAt(plan)) 0f else 1f
        val outEcho = outDeck.echo

        for (f in 0 until frames) {
            if (f > 0 && f % 64 == 0) {
                outDeck.filter.advance()
                inDeck.filter.advance()
            }
            val base = f * OUTPUT_CHANNELS
            for (ch in 0 until OUTPUT_CHANNELS) {
                val idx = base + ch
                var o = outDeck.filter.filter(ch, outScratch[idx]) * outGain
                if (useEcho && outEcho != null) {
                    o = outEcho.process(o, echoSend, echoDry)
                }
                val n = inDeck.filter.filter(ch, inScratch[idx]) * inGain
                val mixed = (o + n) * headroom
                mixScratch[idx] = if (abs(mixed) > 0.96f) tanh(mixed.toDouble()).toFloat() else mixed
            }
        }

        val activeDeck = if (tr.handoffFired) inDeck else outDeck
        writeToSink(mixScratch, frames, 0L, activeDeck.transitionRate, outRate)

        tr.mixedFrames += frames
        val endProgress = (tr.mixedFrames.toFloat() / tr.totalFrames.toFloat()).coerceIn(0f, 1f)
        _smartMixProgress.value = endProgress

        if (!tr.handoffFired && endProgress >= DesktopTransitionRide.handoffAt(plan)) {
            fireTransitionHandoff(tr, inDeck.sourcePosUs)
        }
        updatePositionAndBuffer()

        if (tr.mixedFrames >= tr.totalFrames || outDeck.ended) {
            finishTransition(tr)
        }
    }

    private fun pumpLoopTransition(tr: ActiveTransition) {
        val session = tr.loopSession ?: return finishTransition(tr)
        val outRate = sink.format.sampleRate
        val wantFrames = BLOCK_FRAMES

        if (mixScratch.size < wantFrames * OUTPUT_CHANNELS) {
            mixScratch = FloatArray(wantFrames * OUTPUT_CHANNELS)
        }
        session.renderer.render(tr.loopFrame, mixScratch, 0, wantFrames)

        // Blend live outgoing audio in over the first HANDOVER_SEC frames so there is no seam on loop entry.
        if (tr.loopFrame < 0) {
            val (outRead, _) = tr.outgoing.readOutputFrames(
                wantFrames, outScratch, allowSilenceSkip = false, outRate, OUTPUT_CHANNELS,
            )
            val totalEntry = tr.loopEntryTotalFrames.coerceAtLeast(1L).toFloat()
            for (f in 0 until wantFrames) {
                val loopIdx = tr.loopFrame + f
                val blendIn = ((loopIdx + tr.loopEntryTotalFrames).toFloat() / totalEntry).coerceIn(0f, 1f)
                val outG = cos(blendIn * PI * 0.5).toFloat()
                val inG = sin(blendIn * PI * 0.5).toFloat()
                val base = f * OUTPUT_CHANNELS
                for (c in 0 until OUTPUT_CHANNELS) {
                    val live = if (f < outRead) outScratch[base + c] else 0f
                    mixScratch[base + c] = live * outG + mixScratch[base + c] * inG
                }
            }
        }

        val activeRate = if (tr.handoffFired) tr.incoming.transitionRate else tr.outgoing.transitionRate
        writeToSink(mixScratch, wantFrames, 0L, activeRate, outRate)

        tr.loopFrame += wantFrames
        tr.mixedFrames += wantFrames
        val mixSec = tr.loopFrame.toDouble() / outRate
        val endSec = session.clock.elementAt
        _smartMixProgress.value = (mixSec / endSec.coerceAtLeast(0.1)).toFloat().coerceIn(0f, 1f)

        if (!tr.handoffFired && mixSec >= session.clock.releaseAt) {
            val inPosUs = (session.renderer.heard(LoopMixRenderer.IN) * 1_000_000.0).toLong()
            fireTransitionHandoff(tr, inPosUs)
        }
        updatePositionAndBuffer()

        if (mixSec >= endSec) {
            // Seek the live incoming deck to the exact element handover point and settle with normal playback.
            tr.incoming.seek((session.clock.elementTrackTime * 1_000_000.0).toLong())
            finishTransition(tr)
        }
    }

    private fun fireTransitionHandoff(tr: ActiveTransition, incomingTrackUs: Long) {
        tr.handoffFired = true
        val inDeck = tr.incoming
        _currentSong.value = inDeck.song
        _durationMs.value = inDeck.durationMs
        _measuredFormat.value = inDeck.measured
        publishAudioOutputStatus(inDeck)
        val outRate = sink.format.sampleRate.coerceAtLeast(1)
        playhead.reset(
            submittedFrames,
            incomingTrackUs,
            1_000_000.0 * inDeck.transitionRate / outRate,
        )
        onCrossfaded(inDeck.song)
        DesktopTrackLog.log("automix handoff -> ${inDeck.song.title}")
    }

    private fun finishTransition(tr: ActiveTransition) {
        val incoming = tr.incoming
        val outgoing = tr.outgoing
        if (!tr.handoffFired) {
            fireTransitionHandoff(tr, incoming.sourcePosUs)
        }
        incoming.configureDsp(sink.format.sampleRate, OUTPUT_CHANNELS, settingsProvider(), 1.0)
        incoming.filter.open()
        val outRate = sink.format.sampleRate.coerceAtLeast(1)
        playhead.change(submittedFrames, 1_000_000.0 * incoming.transitionRate / outRate)

        currentDeck = incoming
        activeTransition = null
        runCatching { tr.loopSession?.close() }
        outgoing.close()

        _mixing.value = false
        _smartMixProgress.value = 0f
        _smartMixBlend.value = null
        _transitionWindow.value = null
        audioVisual.cancel()

        analyzer.focusOn(incoming.song.id, upcomingSong?.id)
        refreshSmartAnalysisState()
        refreshTransitionPlan(force = true)
    }

    private fun promoteNextGapless(oldDeck: Deck, nextDeck: Deck) {
        upcomingDeck = null
        upcomingSong = null
        upcomingStream = null
        val oldSong = oldDeck.song
        oldDeck.close()
        nextDeck.configureDsp(sink.format.sampleRate, OUTPUT_CHANNELS, settingsProvider(), 1.0)
        currentDeck = nextDeck
        _currentSong.value = nextDeck.song
        _durationMs.value = nextDeck.durationMs
        _measuredFormat.value = nextDeck.measured
        publishAudioOutputStatus(nextDeck)
        val outRate = sink.format.sampleRate.coerceAtLeast(1)
        playhead.reset(
            submittedFrames,
            nextDeck.sourcePosUs,
            1_000_000.0 * nextDeck.transitionRate / outRate,
        )
        onCrossfaded(nextDeck.song)
        onTrackEnded(oldSong)
        analyzer.focusOn(nextDeck.song.id, upcomingSong?.id)
        refreshSmartAnalysisState()
        refreshTransitionPlan(force = true)
    }

    private fun writeToSink(
        samples: FloatArray,
        frames: Int,
        skippedUs: Long,
        transitionRate: Double,
        outRate: Int,
    ) {
        val usPerFrame = 1_000_000.0 * transitionRate / outRate.coerceAtLeast(1)
        if (skippedUs > 0) {
            playhead.change(submittedFrames, usPerFrame, skippedUs.toDouble())
        }
        sink.write(samples, frames * OUTPUT_CHANNELS)
        submittedFrames += frames
    }

    private fun updatePositionAndBuffer() {
        val deck = currentDeck ?: return
        val played = if (sink.isOpen) sink.framesPlayed() else submittedFrames
        val posMs = (playhead.at(played) / 1000L).coerceIn(0L, deck.durationMs.coerceAtLeast(Long.MAX_VALUE / 2))
        if (abs(posMs - _positionMs.value) >= 15L) {
            _positionMs.value = posMs
        }
        val active = activeTransition
        val activeDeck = if (active != null && active.handoffFired) active.incoming else deck
        val bufferedUs = activeDeck.sourcePosUs + activeDeck.ahead.bufferedDurationUs
        _bufferedMs.value = (bufferedUs / 1000L).coerceAtLeast(posMs)
        audioVisual.sample(played, submittedFrames, _isPlaying.value)
    }

    private fun updateBlendVisualState() {
        val tr = activeTransition ?: run {
            _smartMixBlend.value = null
            return
        }
        val bpm = tr.plan.outgoingBpm.takeIf { it > 0 } ?: tr.plan.incomingBpm
        val beatMs = if (bpm > 0) (60_000.0 / bpm).toFloat() else 0f
        _smartMixBlend.value = MixBlend(
            beatMs = beatMs,
            beatAnchorNanos = System.nanoTime(),
            playing = _isPlaying.value,
        )
    }

    private fun refreshSmartAnalysisState() {
        val curId = currentDeck?.song?.id
        val nextId = upcomingSong?.id
        _smartAnalysis.value = SmartAnalysis(
            current = if (curId != null) analyzer.stateFor(curId) else TrackAnalysisState.WAITING,
            next = if (nextId != null) analyzer.stateFor(nextId) else TrackAnalysisState.WAITING,
        )
    }

    private fun cancelTransitionAndResetVisuals(keepDeck: Deck? = null) {
        val tr = activeTransition
        activeTransition = null
        if (tr != null) {
            runCatching { tr.loopSession?.close() }
            if (keepDeck !== tr.outgoing) tr.outgoing.close()
            if (keepDeck !== tr.incoming) tr.incoming.close()
            if (keepDeck != null) {
                currentDeck = keepDeck
                keepDeck.filter.open()
            }
        }
        loopGeneration.incrementAndGet()
        pendingLoopPrep?.session?.let { runCatching { it.close() } }
        pendingLoopPrep = null
        _mixing.value = false
        _smartMixProgress.value = 0f
        _smartMixBlend.value = null
        audioVisual.cancel()
    }

    private fun clearUpcomingInternal() {
        loopGeneration.incrementAndGet()
        pendingLoopPrep?.session?.let { runCatching { it.close() } }
        pendingLoopPrep = null
        upcomingDeck?.close()
        upcomingDeck = null
        upcomingSong = null
        upcomingStream = null
        upcomingOpenFailedForId = null
    }

    private fun parsePerformanceMode(raw: String): AutomixPerformanceMode =
        AutomixPerformanceMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
            ?: AutomixPerformanceMode.BALANCED
}
