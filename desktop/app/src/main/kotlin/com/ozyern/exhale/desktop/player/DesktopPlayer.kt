/*
 * Exhale Project Original (2026)
 * ozyern (github.com/ozyern)
 * Licensed Under GPL-3.0 | see git history for contributors
 */

package com.ozyern.exhale.desktop.player

import com.ozyern.exhale.desktop.automix.AutomixAudioEngine
import com.ozyern.exhale.desktop.automix.MixBlend
import com.ozyern.exhale.desktop.automix.MixTransitionView
import com.ozyern.exhale.desktop.automix.SmartAnalysis
import com.ozyern.exhale.desktop.automix.TransitionWindow
import com.ozyern.exhale.desktop.automix.toDesktopStream
import com.ozyern.exhale.desktop.data.AppSettings
import com.ozyern.exhale.desktop.data.DesktopPrefs
import com.ozyern.exhale.desktop.data.ListeningLog
import com.ozyern.exhale.desktop.data.Settings
import com.ozyern.exhale.innertube.YouTube
import com.ozyern.exhale.innertube.models.AlbumItem
import com.ozyern.exhale.innertube.models.ArtistItem
import com.ozyern.exhale.innertube.models.PlaylistItem
import com.ozyern.exhale.innertube.models.SongItem
import com.ozyern.exhale.innertube.models.WatchEndpoint
import com.ozyern.exhale.innertube.models.YTItem
import com.ozyern.exhale.openflac.OpenFlac
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.ozyern.exhale.connect.ConnectAction
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

enum class RepeatMode { OFF, ALL, ONE }

data class PlayerState(
    val queue: List<SongItem> = emptyList(),
    val index: Int = -1,
    val isLoading: Boolean = false,
    /** The song is open but waiting on the network, so nothing can be heard. Pausing still works. */
    val isBuffering: Boolean = false,
    val isPlaying: Boolean = false,
    val durationSeconds: Double = 0.0,
    /** Bumped on every seek, so what follows this state rather than [DesktopPlayer.position] (Discord) still hears about jumps. */
    val seekGeneration: Int = 0,
    val streamInfo: String? = null,
    val isLossless: Boolean = false,
    val isHiRes: Boolean = false,
    val bitDepth: Int? = null,
    val sampleRate: Int? = null,
    val sourceLabel: String? = null,
    /** The immersive format the music itself is in — Dolby Atmos, TrueHD… — or null for ordinary stereo. */
    val immersive: ImmersiveFormat? = null,
    /** True while a Dolby track goes out to the receiver as it is, decoded there rather than here. */
    val passthrough: Boolean = false,
    val error: String? = null,
    val volume: Int = 100,
    val shuffle: Boolean = false,
    val repeat: RepeatMode = RepeatMode.OFF,
    val transitionWindow: TransitionWindow? = null,
    val mixing: Boolean = false,
    val smartAnalysis: SmartAnalysis = SmartAnalysis(),
    val automixDetail: String? = null,
) {
    val current: SongItem? get() = queue.getOrNull(index)
    val hasNext: Boolean get() = index + 1 < queue.size || (repeat == RepeatMode.ALL && queue.isNotEmpty())
    val hasPrevious: Boolean get() = index > 0
}

/** Queue + transport on top of [Mpv], with the Player & audio settings applied. [scope] must run on the UI dispatcher. */
class DesktopPlayer(private val scope: CoroutineScope) : AutoCloseable {
    private val _state = MutableStateFlow(
        PlayerState(volume = if (AppSettings.current.rememberVolume) DesktopPrefs.volume else 100),
    )
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    /**
     * The playback position, kept out of [state] on purpose. mpv reports it many times a second, and
     * as part of [state] every report recomposed every page, card and control holding it — the whole
     * app, continuously, for as long as music played. Mpv reads it five times a second; the lyrics
     * clock runs smoothly between readings on its own.
     */
    private val _position = MutableStateFlow(0.0)
    val position: StateFlow<Double> = _position.asStateFlow()

    private val _positionReading = MutableStateFlow(
        com.ozyern.exhale.desktop.lyrics.PositionReading(0L, System.nanoTime()),
    )
    val positionReading: StateFlow<com.ozyern.exhale.desktop.lyrics.PositionReading> = _positionReading.asStateFlow()

    private fun publishPosition(seconds: Double) {
        val now = System.nanoTime()
        _position.value = seconds
        _positionReading.value = com.ozyern.exhale.desktop.lyrics.PositionReading((seconds * 1000.0).toLong(), now)
    }

    private val _buffered = MutableStateFlow(0.0)

    /** How far the stream has been fetched, in seconds. Everything past it is not there to seek to yet. */
    val buffered: StateFlow<Double> = _buffered.asStateFlow()

    private var loadJob: Job? = null
    private var queueJob: Job? = null
    private var skipJob: Job? = null
    private var volumeSaveJob: Job? = null
    private var autoplayJob: Job? = null
    private var prewarmJob: Job? = null
    private var crossfadeJob: Job? = null

    /** The song mpv actually has loaded — differs from the queue's current song after a restore. */
    @Volatile private var loadedSongId: String? = null
    @Volatile private var pendingSeek: Double? = null
    @Volatile private var normalizationDb = 0.0
    @Volatile private var fade = 1.0
    @Volatile private var autoplaySeedId: String? = null
    @Volatile private var pendingSeekTargetSec: Double? = null
    @Volatile private var pendingSeekUntilNanos: Long = 0L
    private var lastPersistAt = 0L
    private var unshuffled: List<SongItem>? = null

    private val _sleepAt = MutableStateFlow<Long?>(null)
    /** When the sleep timer pauses playback, or null. */
    val sleepTimerEndsAt: StateFlow<Long?> = _sleepAt.asStateFlow()
    private val _sleepAtEndOfSong = MutableStateFlow(false)
    val sleepAtEndOfSong: StateFlow<Boolean> = _sleepAtEndOfSong.asStateFlow()
    private var sleepJob: Job? = null

    @Volatile private var activeEngineIsAutomix = false
    private val upcomingStreamMeta = java.util.concurrent.ConcurrentHashMap<String, ResolvedStream>()
    private var upcomingPrepareJob: Job? = null

    private val automixEngine = AutomixAudioEngine(
        scope = scope,
        onReady = { song ->
            scope.launch {
                if (!activeEngineIsAutomix || _state.value.current?.id != song.id) return@launch
                failuresInARow = 0
                _state.update {
                    it.copy(
                        isLoading = false,
                        isBuffering = false,
                        error = null,
                    )
                }
                WindowsMediaSession.setPlaying(true)
                persistQueue()
                prefetchNext(_state.value.index)
            }
        },
        onCrossfaded = { incoming ->
            scope.launch {
                if (!activeEngineIsAutomix) return@launch
                handleAutomixCrossfaded(incoming)
            }
        },
        onTrackEnded = { ended ->
            scope.launch {
                if (!activeEngineIsAutomix) return@launch
                if (_state.value.current?.id == ended.id) {
                    onTrackEnded()
                }
            }
        },
        onError = { song, error ->
            scope.launch {
                if (!activeEngineIsAutomix || _state.value.current?.id != song.id) return@launch
                _state.update { it.copy(isLoading = false, error = StreamResolver.explain(error, song.title)) }
                scheduleAutoSkip()
            }
        },
    )

    val smartMixView: StateFlow<MixTransitionView?> get() = automixEngine.smartMixView
    val smartMixProgress: StateFlow<Float> get() = automixEngine.smartMixProgress
    val smartMixBlend: StateFlow<MixBlend?> get() = automixEngine.smartMixBlend
    val automixDetail: StateFlow<String?> get() = automixEngine.automixDetail
    internal val automixVisual get() = automixEngine.audioVisual

    private var appliedFilters: String? = null
    /** The track mpv has open, once it's loaded: what [AudioEffects.filterChain] must leave alone. */
    @Volatile private var sourceAudio: SourceAudio? = null
    private var appliedPassthrough: Boolean? = null
    private var appliedSpeed: Float? = null
    private var appliedPitchCorrection: Boolean? = null
    private var appliedProxy: String? = null
    private var appliedGain: Double? = null
    private var appliedChannels: String? = null
    private var appliedExclusive: Boolean? = null
    private var appliedResampler: String? = null
    private var probeJob: Job? = null

    /** The song already given one fresh-URL retry after mpv failed on it; see onError. */
    @Volatile private var retriedSongId: String? = null

    /** The copy playing came from a lossless source, so YouTube's stream is there to fall back on. */
    @Volatile private var playingFromLibrary = false

    /** The stream playing is lossless at all: a FLAC-page song, a library copy, or YouTube's own FLAC. */
    @Volatile private var playingLossless = false

    /** The address the stream playing was issued under, before any shortcut to its server. */
    @Volatile private var playingOriginalUrl: String? = null

    /** Times this load has run dry since it started playing. */
    private var rebuffers = 0
    private var stallJob: Job? = null

    /** Songs in a row that wouldn't start; see [scheduleAutoSkip]. */
    private var failuresInARow = 0

    // Your Sound Chem: how long the loaded song has actually been heard — playing time, not position,
    // so seeking around a song doesn't count as listening to it.
    @Volatile private var listenSong: SongItem? = null
    @Volatile private var listenedMs = 0L
    @Volatile private var lastListenTick = 0L

    private inner class DeckListener : Mpv.Listener {
        @Volatile var owner: Mpv? = null

        override fun onFileLoaded() {
            val deck = owner ?: return
            if (activeEngineIsAutomix && (deck === mpv || deck === incomingMpv)) return
            if (deck === incomingMpv) {
                scope.launch {
                    if (deck === incomingMpv) incomingLoaded = true
                }
                return
            }
            if (deck !== mpv) return
            pendingSeek?.let {
                pendingSeek = null
                mpv.seekTo(it)
            }
            _state.update { it.copy(isLoading = false, isPlaying = true) }
            WindowsMediaSession.setPlaying(true)
            scope.launch {
                probeSource()
                probeOutput()
            }
        }

        override fun onEndOfFile() {
            val deck = owner ?: return
            if (activeEngineIsAutomix && (deck === mpv || deck === incomingMpv)) return
            if (deck === incomingMpv) {
                if (crossfadeJob?.isActive == true) inDeckEndedEarly = true
                return
            }
            if (deck !== mpv) return
            if (crossfadeJob?.isActive == true) {
                outDeckEndedEarly = true
                return
            }
            flushListen()
            scope.launch {
                if (deck !== mpv) return@launch
                onTrackEnded()
            }
        }

        override fun onError(message: String) {
            val deck = owner ?: return
            if (activeEngineIsAutomix && (deck === mpv || deck === incomingMpv)) return
            if (deck === incomingMpv) {
                scope.launch {
                    if (deck === incomingMpv) {
                        val failedId = incomingSongId
                        cancelAutomixHandoff()
                        prewarmFailedSongId = failedId
                    }
                }
                return
            }
            if (deck !== mpv) return
            if (crossfadeJob?.isActive == true) {
                outDeckEndedEarly = true
                return
            }
            scope.launch {
                if (deck !== mpv) return@launch
                if (recover(message)) return@launch
                _state.update { it.copy(isLoading = false, isBuffering = false, isPlaying = false, error = message) }
                scheduleAutoSkip()
            }
        }

        override fun onBufferingChanged(buffering: Boolean) {
            if (activeEngineIsAutomix) return
            if (owner !== mpv) return
            scope.launch { onBuffering(buffering) }
        }

        override fun onPositionChanged(seconds: Double) {
            val deck = owner ?: return
            if (activeEngineIsAutomix && (deck === mpv || deck === incomingMpv)) return
            if (deck !== mpv) return
            if (failuresInARow != 0 && seconds > 1.0) scope.launch { failuresInARow = 0 }
            // Only called while playing, a few times a second; a gap longer than a second is a stall
            // or a resume, not listening.
            if (listenSong != null) {
                val now = System.nanoTime()
                if (lastListenTick != 0L) listenedMs += ((now - lastListenTick) / 1_000_000L).coerceIn(0L, 1_000L)
                lastListenTick = now
            }
            // mpv's clock is the video's in video mode; everything else (the bar, the lyrics) runs on
            // the song's, which starts the length of the video's intro later.
            val songSeconds = (seconds - videoOffsetSec).coerceAtLeast(0.0)
            val seekTarget = pendingSeekTargetSec
            if (seekTarget != null) {
                if (kotlin.math.abs(songSeconds - seekTarget) < 1.5 || System.nanoTime() > pendingSeekUntilNanos) {
                    pendingSeekTargetSec = null
                    pendingSeekUntilNanos = 0L
                } else {
                    return
                }
            }
            publishPosition(songSeconds)
            _buffered.value = ((deck.bufferedTo() ?: 0.0) - videoOffsetSec).coerceAtLeast(0.0)
            scope.launch {
                if (deck !== mpv) return@launch
                updateFade(songSeconds)
                maybeAutomix(songSeconds)
            }
            val now = System.currentTimeMillis()
            if (now - lastPersistAt > 10_000) {
                lastPersistAt = now
                scope.launch { persistQueue() }
            }
        }

        override fun onDurationChanged(seconds: Double) {
            val deck = owner ?: return
            if (activeEngineIsAutomix && (deck === mpv || deck === incomingMpv)) return
            if (deck === incomingMpv) {
                scope.launch {
                    if (deck === incomingMpv && seconds > 0.0) incomingDuration = seconds
                }
                return
            }
            if (deck !== mpv) return
            _state.update { it.copy(durationSeconds = seconds) }
        }

        override fun onPauseChanged(paused: Boolean) {
            val deck = owner ?: return
            if (activeEngineIsAutomix && (deck === mpv || deck === incomingMpv)) return
            if (deck !== mpv) return
            lastListenTick = 0L
            _state.update { it.copy(isPlaying = !paused && it.current != null) }
            WindowsMediaSession.setPlaying(!paused)
            if (crossfadeJob?.isActive == true) {
                incomingMpv?.setPaused(paused)
            }
        }
    }

    // Rebuilt when the song switches between sound and picture: mpv's window is fixed once it starts.
    @Volatile private var mpvListener: DeckListener = DeckListener()
    @Volatile private var mpv: Mpv = Mpv(mpvListener).also { mpvListener.owner = it }
    @Volatile private var standbyMpv: Mpv? = null
    @Volatile private var standbyListener: DeckListener? = null
    @Volatile private var incomingMpv: Mpv? = null
    @Volatile private var incomingSongId: String? = null
    @Volatile private var incomingSongIndex: Int = -1
    @Volatile private var incomingStream: ResolvedStream? = null
    @Volatile private var incomingLoaded: Boolean = false
    @Volatile private var incomingDuration: Double = 0.0
    @Volatile private var prewarmFailedSongId: String? = null
    @Volatile private var outDeckEndedEarly: Boolean = false
    @Volatile private var inDeckEndedEarly: Boolean = false

    private val _videoMode = MutableStateFlow(false)

    /** Whether this song is playing as a video rather than as sound alone. */
    val videoMode: StateFlow<Boolean> = _videoMode.asStateFlow()

    private val _videoQualities = MutableStateFlow<List<Int>>(emptyList())

    /** The heights this video has, for the picker — so it never offers 4K to a video that hasn't got it. */
    val videoQualities: StateFlow<List<Int>> = _videoQualities.asStateFlow()

    private val _videoAspect = MutableStateFlow(16f / 9f)

    /** The shape of the picture now playing, so the surface can be cut to it rather than letterbox it. */
    val videoAspect: StateFlow<Float> = _videoAspect.asStateFlow()

    private val _videoAvailable = MutableStateFlow(false)

    /** Whether YouTube has a video of what's playing — an official video, a live take — at all. */
    val videoAvailable: StateFlow<Boolean> = _videoAvailable.asStateFlow()

    @Volatile private var videoSurface: Long? = null

    init {
        scope.launch { AppSettings.state.collect { applyEngineSettings(it) } }
        // Whether there's a video of whatever is playing — the song itself, or the music video made
        // for it when the song is an album track — so it's known for a song restored from last time
        // as well as one just started.
        scope.launch {
            state.map { it.current }.distinctUntilChanged { a, b -> a?.id == b?.id }.collect { song ->
                _videoAvailable.value = false
                if (song == null || OpenFlacSongs.isFlacId(song.id)) return@collect
                val answer = runCatching { MusicVideoMatch.videoIdFor(song) != null }.getOrDefault(false)
                if (_state.value.current?.id == song.id) _videoAvailable.value = answer
            }
        }
        // Whatever lossless music is already on this PC, ready before the first song plays.
        scope.launch { runCatching { LosslessLibrary.ensureDefaultSource() } }
        restoreQueue()
        // The first song after launch pays for everything the rest are spared — YouTube's player script,
        // the client that works — so the restored song is worked out now, while the window is still coming up.
        _state.value.current?.takeUnless { OpenFlacSongs.isFlacId(it.id) }?.let { song -> scope.launch { runCatching { StreamResolver.warm(song.id) } } }

        scope.launch {
            automixEngine.positionMs.collect { ms ->
                if (!activeEngineIsAutomix) return@collect
                val posSec = ms / 1000.0
                publishPosition(posSec)
                if (_state.value.isPlaying && listenSong != null) {
                    val now = System.nanoTime()
                    if (lastListenTick != 0L) listenedMs += ((now - lastListenTick) / 1_000_000L).coerceIn(0L, 1_000L)
                    lastListenTick = now
                }
                if (failuresInARow != 0 && posSec > 1.0) failuresInARow = 0
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastPersistAt > 10_000) {
                    lastPersistAt = nowMs
                    persistQueue()
                }
            }
        }
        scope.launch {
            automixEngine.bufferedMs.collect { ms ->
                if (activeEngineIsAutomix) _buffered.value = ms / 1000.0
            }
        }
        scope.launch {
            automixEngine.isPlaying.collect { playing ->
                if (!activeEngineIsAutomix) return@collect
                if (!playing) lastListenTick = 0L
                _state.update { it.copy(isPlaying = playing && it.current != null) }
                WindowsMediaSession.setPlaying(playing)
            }
        }
        scope.launch {
            automixEngine.durationMs.collect { ms ->
                if (activeEngineIsAutomix && ms > 0L) {
                    _state.update { it.copy(durationSeconds = ms / 1000.0) }
                }
            }
        }
        scope.launch {
            automixEngine.transitionWindow.collect { window ->
                _state.update { it.copy(transitionWindow = if (activeEngineIsAutomix) window else null) }
            }
        }
        scope.launch {
            automixEngine.mixing.collect { mix ->
                _state.update { it.copy(mixing = activeEngineIsAutomix && mix) }
            }
        }
        scope.launch {
            automixEngine.smartAnalysis.collect { smart ->
                _state.update { it.copy(smartAnalysis = smart) }
            }
        }
        scope.launch {
            automixEngine.automixDetail.collect { detail ->
                _state.update { it.copy(automixDetail = if (activeEngineIsAutomix) detail else null) }
            }
        }
    }

    /** Settings that act on the audio engine itself. */
    private fun applyEngineSettings(settings: Settings) {
        val opened = AudioOutputStatus.state.value?.channels
        val sourceChannels = sourceAudio?.channels
        val chain = AudioEffects.filterChain(settings, opened, sourceChannels = sourceChannels)
        if (chain != appliedFilters) {
            // A libmpv without the upmix filter refuses the whole chain; keep the rest of it. And one
            // without 8D's graph either, so the equalizer at least survives — as the linear-phase FIR if
            // this build has it, as the classic band filters if not.
            val fallbacks = sequenceOf(
                chain,
                AudioEffects.filterChain(settings.copy(spatialAudio = "OFF")),
                AudioEffects.filterChain(settings.copy(spatialAudio = "OFF", eightD = false)),
                AudioEffects.filterChain(settings, opened, linearPhase = false, sourceChannels = sourceChannels),
                AudioEffects.filterChain(settings.copy(spatialAudio = "OFF", eightD = false), linearPhase = false),
            )
            fallbacks.firstOrNull { mpv.setProperty("af", it) }
            appliedFilters = chain
        }
        // Dolby passthrough: Dolby Digital, Dolby Digital Plus (and the Atmos it carries) and TrueHD go
        // to the receiver or soundbar bit for bit, which decodes them — Atmos' objects and all — rather
        // than Exhale decoding them to channels. Stereo music is unaffected; it isn't in those codecs.
        if (settings.dolbyPassthrough != appliedPassthrough) {
            mpv.setProperty("audio-spdif", if (settings.dolbyPassthrough) ImmersiveAudio.PassthroughCodecs else "")
            appliedPassthrough = settings.dolbyPassthrough
        }
        val channels = AudioEffects.outputChannels(settings)
        val resampler = AudioEffects.resamplerOptions(settings)
        if (channels != appliedChannels || settings.exclusiveAudio != appliedExclusive || resampler != appliedResampler) {
            val firstTime = appliedChannels == null
            mpv.setProperty("audio-channels", channels)
            // Should anything still fold surround down to stereo, it is scaled to fit rather than clipped.
            mpv.setProperty("audio-normalize-downmix", "yes")
            mpv.setProperty("audio-exclusive", if (settings.exclusiveAudio) "yes" else "no")
            mpv.setProperty("audio-swresample-o", resampler)
            appliedChannels = channels
            appliedExclusive = settings.exclusiveAudio
            appliedResampler = resampler
            if (!firstTime) {
                mpv.reloadAudioOutput()
                probeOutput()
            }
        }
        // A Sound preset plays the song like a record at another speed, the pitch going with it; the
        // plain speed setting keeps the pitch where it was.
        val speed = AudioEffects.effectiveSpeed(settings)
        val pitchCorrection = AudioEffects.pitchCorrection(settings)
        if (speed != appliedSpeed || pitchCorrection != appliedPitchCorrection) {
            mpv.setProperty("audio-pitch-correction", if (pitchCorrection) "yes" else "no")
            mpv.setProperty("speed", String.format(Locale.US, "%.2f", speed))
            appliedSpeed = speed
            appliedPitchCorrection = pitchCorrection
        }
        val proxy = if (settings.proxyEnabled && settings.proxyType == "HTTP" && settings.proxyUrl.isNotBlank()) {
            if ("://" in settings.proxyUrl) settings.proxyUrl.trim() else "http://${settings.proxyUrl.trim()}"
        } else {
            ""
        }
        if (proxy != appliedProxy) {
            mpv.setProperty("http-proxy", proxy)
            appliedProxy = proxy
        }
        // The keyboard's own media keys. Only worth claiming while Windows isn't already sending them
        // to Exhale as session buttons.
        MediaKeys.apply(this, settings.mediaKeys && !WindowsMediaSession.active)
        if (settings.exclusiveAudio || !settings.automix || _videoMode.value) {
            cancelAutomixHandoff()
        }
        if (settings.exclusiveAudio) {
            runCatching { standbyMpv?.close() }
            standbyMpv = null
            standbyListener = null
        } else {
            incomingMpv?.let { deck ->
                val gainDb = incomingStream?.loudnessDb?.let { (-it).coerceIn(-20.0, 0.0) } ?: 0.0
                configureDeck(deck, settings, gainDb, resetVolume = crossfadeJob?.isActive != true)
            }
        }
        applyVolume()
        val wasExclusive = appliedExclusive == true
        val reloadForEngineSwitch = loadedSongId != null && (
            (activeEngineIsAutomix && (settings.exclusiveAudio || _videoMode.value)) ||
                (!activeEngineIsAutomix && !wasExclusive && !settings.exclusiveAudio && !_videoMode.value && !settings.dolbyPassthrough && _state.value.passthrough != true && loadedSongId == _state.value.current?.id) ||
                (!activeEngineIsAutomix && wasExclusive && !settings.exclusiveAudio && !_videoMode.value)
            )
        if (reloadForEngineSwitch) {
            val idx = _state.value.index
            if (idx in _state.value.queue.indices) {
                load(idx, startAt = _position.value)
            }
        }
    }

    private fun isDolbyPassthroughMime(mimeType: String?): Boolean {
        val m = mimeType?.lowercase(Locale.US).orEmpty()
        return "ac3" in m || "eac3" in m || "ec-3" in m || "truehd" in m || "mlp" in m || "atmos" in m
    }

    private fun handleAutomixCrossfaded(incoming: SongItem) {
        val current = _state.value
        val candidate = nextQueueIndex(current)
        val resolvedIdx = when {
            candidate != null && current.queue.getOrNull(candidate)?.id == incoming.id -> candidate
            else -> current.queue.indexOfFirst { it.id == incoming.id }
        }
        if (resolvedIdx !in current.queue.indices) return

        flushListen()
        listenSong = incoming
        loadedSongId = incoming.id
        DesktopPrefs.recordPlayed(incoming)

        val meta = upcomingStreamMeta.remove(incoming.id)
        if (meta != null) {
            normalizationDb = meta.loudnessDb?.let { (-it).coerceIn(-20.0, 0.0) } ?: 0.0
            playingFromLibrary = meta.sourceLabel != null
            playingLossless = meta.lossless
            playingOriginalUrl = meta.url
            LosslessLibrary.announce(incoming.id.takeIf { playingFromLibrary })
        }

        val hiRes = meta?.let {
            it.lossless && ((it.sampleRate ?: 0) > 48_000 || (it.bitDepth ?: 0) > 16 || it.describe().contains("HI_RES", true))
        } ?: current.isHiRes

        _state.update {
            it.copy(
                index = resolvedIdx,
                isLoading = false,
                isBuffering = false,
                durationSeconds = incoming.duration?.toDouble() ?: it.durationSeconds,
                streamInfo = meta?.describe() ?: it.streamInfo,
                isLossless = meta?.lossless ?: false,
                isHiRes = hiRes,
                bitDepth = meta?.bitDepth,
                sampleRate = meta?.sampleRate,
                sourceLabel = meta?.let { m -> if (m.lossless) "Sabrina's Basement" else m.sourceLabel },
                error = null,
            )
        }
        WindowsMediaSession.nowPlaying(incoming.title, incoming.artists.joinToString { it.name })
        WindowsMediaSession.setPlaying(_state.value.isPlaying)
        persistQueue()
        prefetchNext(resolvedIdx)
    }

    /**
     * The user's level, scaled by the fade, over a pre-amp that brings every track to YouTube's
     * loudness target. Like Android's normalizeFactor, it only ever turns a loud track down.
     */
    private fun applyVolume() {
        automixEngine.setVolume((_state.value.volume / 100f).coerceIn(0f, 1f))
        val gain = if (AppSettings.current.normalization) normalizationDb else 0.0
        if (gain != appliedGain) {
            mpv.setProperty("volume-gain", String.format(Locale.US, "%.2f", gain))
            appliedGain = gain
        }
        if (crossfadeJob?.isActive != true) {
            mpv.setVolume(_state.value.volume * fade)
        }
    }

    /**
     * What the music itself is: its codec, channels, and whether it's Dolby Atmos. A multichannel
     * source must never meet the stereo upmix (it would rebuild the surrounds from the front pair and
     * throw the real ones away), so the effects are laid out again once this is known.
     */
    private suspend fun probeSource() {
        val source = withContext(Dispatchers.IO) { ImmersiveAudio.fromTrackList(mpv.getProperty("track-list")) }
        sourceAudio = source
        val passthrough = AppSettings.current.dolbyPassthrough &&
            source?.codec in setOf("ac3", "eac3", "truehd") &&
            withContext(Dispatchers.IO) { mpv.getProperty("audio-out-params/format") }?.startsWith("spdif") == true
        _state.update { it.copy(immersive = source?.format, passthrough = passthrough) }
        applyEngineSettings(AppSettings.current)
    }

    /** Reads back what the audio device actually opened with — Settings and the player badge show it. */
    private fun probeOutput() {
        probeJob?.cancel()
        probeJob = scope.launch {
            delay(900)
            val output = withContext(Dispatchers.IO) {
                val channels = mpv.getProperty("audio-out-params/channel-count")?.toIntOrNull() ?: return@withContext null
                AudioOutput(
                    channels = channels,
                    sampleRate = mpv.getProperty("audio-out-params/samplerate")?.toIntOrNull(),
                    codec = mpv.getProperty("audio-codec-name"),
                    driver = mpv.getProperty("current-ao"),
                    exclusive = AppSettings.current.exclusiveAudio,
                )
            }
            if (output != null) {
                val before = AudioOutputStatus.state.value?.channels
                AudioOutputStatus.publish(output)
                // The upmix follows what the device opened, so it is laid out (or taken away) now.
                if (output.channels != before) applyEngineSettings(AppSettings.current)
            }
        }
    }

    private fun transitionSeconds(settings: Settings = AppSettings.current): Double = when {
        settings.automix -> when (settings.automixPerformance) {
            "EFFICIENT" -> 5.0
            "PERFORMANCE" -> 9.0
            else -> 7.0
        }
        else -> settings.crossfadeSeconds.toDouble()
    }

    /** "Fade between songs" & Automix: equal-power sinusoidal curve for Automix, linear for plain crossfade. */
    private fun updateFade(position: Double) {
        if (crossfadeJob?.isActive == true) return
        val settings = AppSettings.current
        if (settings.automix) {
            if (fade != 1.0) {
                fade = 1.0
                applyVolume()
            }
            return
        }
        val seconds = transitionSeconds(settings)
        val duration = _state.value.durationSeconds
        val target = if (seconds <= 0.0 || duration <= 0.0) {
            1.0
        } else {
            val outT = ((duration - position) / seconds).coerceIn(0.0, 1.0)
            val inT = (position / (seconds / 2.0).coerceAtLeast(0.5)).coerceIn(0.0, 1.0)
            minOf(outT, inT)
        }
        if (abs(target - fade) >= 0.02 || (target == 1.0 && fade != 1.0)) {
            fade = target
            applyVolume()
        }
    }

    private fun nextQueueIndex(current: PlayerState = _state.value): Int? = when {
        current.index + 1 < current.queue.size -> current.index + 1
        current.repeat == RepeatMode.ALL && current.queue.isNotEmpty() -> 0
        else -> null
    }

    private fun ensureAutoplayQueue() {
        val s = AppSettings.current
        if (!s.autoplay && !s.automix) return
        val current = _state.value
        val seed = current.current ?: return
        if (current.repeat != RepeatMode.OFF || current.index < current.queue.size - 1) return
        if (autoplaySeedId == seed.id || OpenFlacSongs.isFlacId(seed.id)) return
        autoplaySeedId = seed.id
        autoplayJob?.cancel()
        autoplayJob = scope.launch {
            withContext(Dispatchers.IO) {
                YouTube.next(WatchEndpoint(videoId = seed.id), followAutomixPreview = true)
            }.onSuccess { result ->
                val existingIds = _state.value.queue.mapTo(HashSet()) { it.id }
                val additions = result.items.filter { it.id !in existingIds }.let {
                    if (_state.value.shuffle) it.shuffled() else it
                }
                if (additions.isNotEmpty()) {
                    _state.update { it.copy(queue = it.queue + additions) }
                    persistQueue()
                    if (activeEngineIsAutomix) prefetchNext(_state.value.index)
                }
            }
        }
    }

    private fun cancelAutomixHandoff() {
        prewarmJob?.cancel()
        prewarmJob = null
        crossfadeJob?.cancel()
        crossfadeJob = null
        incomingMpv?.let {
            runCatching { it.stop() }
            it.setVolume(0.0)
        }
        incomingMpv = null
        incomingSongId = null
        incomingSongIndex = -1
        incomingStream = null
        incomingLoaded = false
        incomingDuration = 0.0
        prewarmFailedSongId = null
        outDeckEndedEarly = false
        inDeckEndedEarly = false
        fade = 1.0
        applyVolume()
    }

    private fun getOrCreateStandbyDeck(): Mpv {
        standbyMpv?.let { return it }
        val listener = DeckListener()
        val deck = Mpv(listener)
        listener.owner = deck
        standbyListener = listener
        standbyMpv = deck
        return deck
    }

    private fun configureDeck(deck: Mpv, settings: Settings, gainDb: Double, resetVolume: Boolean = true) {
        val opened = AudioOutputStatus.state.value?.channels
        val chain = AudioEffects.filterChain(settings, opened, sourceChannels = null)
        val fallbacks = sequenceOf(
            chain,
            AudioEffects.filterChain(settings.copy(spatialAudio = "OFF")),
            AudioEffects.filterChain(settings.copy(spatialAudio = "OFF", eightD = false)),
            AudioEffects.filterChain(settings, opened, linearPhase = false, sourceChannels = null),
            AudioEffects.filterChain(settings.copy(spatialAudio = "OFF", eightD = false), linearPhase = false),
        )
        fallbacks.firstOrNull { deck.setProperty("af", it) }
        deck.setProperty("audio-spdif", if (settings.dolbyPassthrough) ImmersiveAudio.PassthroughCodecs else "")
        deck.setProperty("audio-channels", AudioEffects.outputChannels(settings))
        deck.setProperty("audio-normalize-downmix", "yes")
        deck.setProperty("audio-exclusive", if (settings.exclusiveAudio) "yes" else "no")
        deck.setProperty("audio-swresample-o", AudioEffects.resamplerOptions(settings))
        deck.setProperty("volume-gain", String.format(Locale.US, "%.2f", if (settings.normalization) gainDb else 0.0))
        val speed = AudioEffects.effectiveSpeed(settings)
        val pitchCorrection = AudioEffects.pitchCorrection(settings)
        deck.setProperty("audio-pitch-correction", if (pitchCorrection) "yes" else "no")
        deck.setProperty("speed", String.format(Locale.US, "%.2f", speed))
        val proxy = if (settings.proxyEnabled && settings.proxyType == "HTTP" && settings.proxyUrl.isNotBlank()) {
            if ("://" in settings.proxyUrl) settings.proxyUrl.trim() else "http://${settings.proxyUrl.trim()}"
        } else {
            ""
        }
        deck.setProperty("http-proxy", proxy)
        audioDevice?.let { deck.setProperty("audio-device", it) }
        if (resetVolume) deck.setVolume(0.0)
    }

    private fun maybeAutomix(position: Double) {
        val settings = AppSettings.current
        if (!settings.automix || _videoMode.value || settings.exclusiveAudio || _sleepAtEndOfSong.value) return
        if (crossfadeJob?.isActive == true) return
        val current = _state.value
        if (current.repeat == RepeatMode.ONE || current.isLoading) return
        val duration = current.durationSeconds
        val transSec = transitionSeconds(settings)
        if (duration <= transSec * 2.0 + 4.0) return

        val remaining = (duration - position).coerceAtLeast(0.0)
        if (remaining <= transSec + 14.0) {
            ensureAutoplayQueue()
            val nextIdx = nextQueueIndex(current)
            val nextSong = nextIdx?.let { current.queue.getOrNull(it) }
            if (nextSong == null) {
                if (incomingSongId != null) cancelAutomixHandoff()
                return
            }
            if (incomingSongId != null && incomingSongId != nextSong.id) {
                cancelAutomixHandoff()
            }
            if (incomingSongId == nextSong.id) {
                incomingSongIndex = nextIdx
            } else if (prewarmJob == null && prewarmFailedSongId != nextSong.id) {
                incomingSongId = nextSong.id
                incomingSongIndex = nextIdx
                incomingLoaded = false
                incomingDuration = nextSong.duration?.toDouble() ?: 0.0
                val expectedId = nextSong.id
                prewarmJob = scope.launch {
                    try {
                        val direct = OpenFlacSongs.streamFor(nextSong.id)
                        val resolved = direct?.let { Result.success(it) } ?: chooseStream(nextSong)
                        resolved.onSuccess { stream ->
                            ensureActive()
                            val latest = AppSettings.current
                            if (!latest.automix || latest.exclusiveAudio || _videoMode.value || incomingSongId != expectedId) {
                                return@onSuccess
                            }
                            val deck = getOrCreateStandbyDeck()
                            val gainDb = stream.loudnessDb?.let { (-it).coerceIn(-20.0, 0.0) } ?: 0.0
                            configureDeck(deck, latest, gainDb)
                            incomingStream = stream
                            incomingMpv = deck
                            deck.load(OpenFlac.fastUrl(stream.url), stream.headers, lossless = stream.lossless, paused = true)
                        }.onFailure {
                            if (it !is CancellationException && incomingSongId == expectedId) {
                                incomingSongId = null
                                incomingSongIndex = -1
                                prewarmFailedSongId = expectedId
                            }
                        }
                    } finally {
                        if (prewarmJob === coroutineContext[Job]) {
                            prewarmJob = null
                        }
                    }
                }
            }
        }

        if (remaining <= transSec && incomingLoaded && incomingMpv != null && crossfadeJob == null) {
            startAutomixCrossfade(transSec)
        }
    }

    private fun startAutomixCrossfade(transSec: Double) {
        val outDeck = mpv
        val outListener = mpvListener
        val inDeck = incomingMpv ?: return
        val inListener = standbyListener ?: return
        val current = _state.value
        val nextIdx = nextQueueIndex(current) ?: run {
            cancelAutomixHandoff()
            return
        }
        val nextSong = current.queue.getOrNull(nextIdx) ?: run {
            cancelAutomixHandoff()
            return
        }
        if (nextSong.id != incomingSongId) {
            cancelAutomixHandoff()
            return
        }
        val stream = incomingStream ?: return

        val speed = AudioEffects.effectiveSpeed(AppSettings.current).toDouble().coerceAtLeast(0.25)
        val outPos = outDeck.position() ?: _position.value
        val outRemaining = (current.durationSeconds - outPos).coerceAtLeast(0.0)
        val outRemainingWall = outRemaining / speed
        val actualTransSec = minOf(transSec, (outRemainingWall - 0.25).coerceAtLeast(0.35))
        val initialOutFactor = fade.coerceIn(0.0, 1.0)

        outDeckEndedEarly = false
        inDeckEndedEarly = false
        crossfadeJob = scope.launch {
            inDeck.setVolume(0.0)
            inDeck.setPaused(false)
            var elapsed = 0.0
            var lastGainIn = 0.0
            var lastTickNs = System.nanoTime()
            val stepMs = 33L
            while (elapsed < actualTransSec && !outDeckEndedEarly && !inDeckEndedEarly) {
                if (!_state.value.isPlaying) {
                    delay(60)
                    lastTickNs = System.nanoTime()
                    continue
                }
                val nowNs = System.nanoTime()
                elapsed += (nowNs - lastTickNs).coerceAtLeast(0L) / 1_000_000_000.0
                lastTickNs = nowNs
                val t = (elapsed / actualTransSec).coerceIn(0.0, 1.0)
                val outGain = initialOutFactor * cos(t * PI / 2.0)
                val inGain = sin(t * PI / 2.0)
                lastGainIn = inGain
                val vol = _state.value.volume.toDouble()
                outDeck.setVolume(vol * outGain)
                inDeck.setVolume(vol * inGain)
                if (t >= 1.0) break
                delay(stepMs)
            }

            if (outDeckEndedEarly && !inDeckEndedEarly && lastGainIn < 0.99) {
                val rampSteps = 8
                for (step in 1..rampSteps) {
                    if (inDeckEndedEarly) break
                    val k = step / rampSteps.toDouble()
                    val gain = lastGainIn + (1.0 - lastGainIn) * k
                    inDeck.setVolume(_state.value.volume.toDouble() * gain)
                    delay(30L)
                }
            }

            // Promote incoming deck to primary active deck and recycle outgoing deck as standby.
            flushListen()
            runCatching { outDeck.stop() }
            outDeck.setVolume(0.0)

            mpv = inDeck
            mpvListener = inListener
            standbyMpv = outDeck
            standbyListener = outListener

            val promotedDuration = inDeck.getProperty("duration")?.toDoubleOrNull()?.takeIf { it > 0.0 }
                ?: incomingDuration.takeIf { it > 0.0 }
                ?: nextSong.duration?.toDouble()
                ?: 0.0
            val promotedIdx = _state.value.queue.indexOfFirst { it.id == nextSong.id }.takeIf { it >= 0 } ?: nextIdx

            incomingMpv = null
            incomingSongId = null
            incomingSongIndex = -1
            incomingStream = null
            incomingLoaded = false
            incomingDuration = 0.0
            prewarmFailedSongId = null
            outDeckEndedEarly = false
            val endedToo = inDeckEndedEarly
            inDeckEndedEarly = false
            prewarmJob = null
            crossfadeJob = null

            fade = 1.0
            sourceAudio = null
            normalizationDb = stream.loudnessDb?.let { (-it).coerceIn(-20.0, 0.0) } ?: 0.0
            loadedSongId = nextSong.id
            listenSong = nextSong
            playingFromLibrary = stream.sourceLabel != null
            playingLossless = stream.lossless
            playingOriginalUrl = stream.url
            appliedGain = null
            applyVolume()

            val isHiRes = stream.lossless && ((stream.sampleRate ?: 0) > 48_000 || (stream.bitDepth ?: 0) > 16 || stream.describe().contains("HI_RES", true))
            publishPosition(inDeck.position() ?: 0.0)
            _buffered.value = inDeck.bufferedTo() ?: 0.0
            _state.update {
                it.copy(
                    index = promotedIdx,
                    isLoading = false,
                    isBuffering = false,
                    isPlaying = !endedToo,
                    durationSeconds = promotedDuration,
                    streamInfo = stream.describe(),
                    isLossless = stream.lossless,
                    isHiRes = isHiRes,
                    bitDepth = stream.bitDepth,
                    sampleRate = stream.sampleRate,
                    sourceLabel = if (stream.lossless) "Sabrina's Basement" else stream.sourceLabel,
                    immersive = null,
                    passthrough = false,
                    error = null,
                )
            }
            WindowsMediaSession.nowPlaying(nextSong.title, nextSong.artists.joinToString { it.name })
            WindowsMediaSession.setPlaying(!endedToo)
            DesktopPrefs.recordPlayed(nextSong)
            persistQueue()
            prefetchNext(promotedIdx)
            if (endedToo) {
                flushListen()
                onTrackEnded()
            } else {
                probeSource()
                probeOutput()
            }
        }
    }

    /**
     * A song that won't play, or has stopped: move it to another copy where there is one, keeping the
     * place. A lossless copy goes first to YouTube's stream of the same song; a YouTube URL gets one
     * fresh try, since they go stale and get throttled. False when nothing is left to try.
     */
    private fun recover(reason: String): Boolean {
        val song = _state.value.current ?: return false
        if (loadedSongId != song.id || _videoMode.value) return false
        stallJob?.cancel()
        val at = _position.value.takeIf { it > 1.0 }
        // If a direct server was at fault, the next try asks archive.org where the file is.
        OpenFlac.forgetServerFor(song.id.removePrefix("flac:"))
        playingOriginalUrl?.let(OpenFlac::forgetServerFor)
        if (playingFromLibrary) {
            println("Exhale: lossless copy of ${song.id} dropped, playing YouTube's — $reason")
            LosslessLibrary.reject(song.id)
            load(_state.value.index, at)
            return true
        }
        if (song.id == retriedSongId) return false
        retriedSongId = song.id
        StreamResolver.forget(song.id)
        println("Exhale: retrying ${song.id} with a fresh stream — $reason")
        load(_state.value.index, at)
        return true
    }

    /**
     * Keeps a song from sitting silent with the bar saying it plays. mpv stops the clock when it runs
     * out of stream and says nothing more, so a server that has gone quiet, or a FLAC file arriving
     * slower than it plays, used to look like a song that simply wasn't playing.
     */
    private fun onBuffering(buffering: Boolean) {
        _state.update { it.copy(isBuffering = buffering) }
        stallJob?.cancel()
        if (!buffering) return
        val started = _position.value > 1.0
        if (started) {
            rebuffers++
            // This connection is slower than the music: more in hand before carrying on, each time it
            // happens, trades many stutters for one wait. Only ever after it has actually run dry.
            val cushion = (Mpv.StartingCushionSeconds * (1 shl rebuffers.coerceAtMost(4))).coerceAtMost(MaxCushionSeconds)
            mpv.setProperty("cache-pause-wait", cushion.toString())
        }
        // Running dry over and over: this connection can't carry this copy. YouTube's stream can.
        if (playingFromLibrary && rebuffers >= MaxRebuffers && recover("kept running out of stream")) return
        // The cushion a lossless stream asks for takes longer to fill before it counts as stuck.
        val patience = if (playingLossless) LosslessStallMs else StallMs
        stallJob = scope.launch {
            delay(patience)
            if (_state.value.isPlaying && _state.value.isBuffering) recover("no data for ${patience / 1000} s")
        }
    }

    /**
     * What this song should play from. FLAC comes first wherever it can be had: a copy from the
     * listener's sources, or YouTube's own FLAC rendition when it offers one. Both are asked at once.
     * If YouTube's answer is itself FLAC there is nothing to wait for; otherwise the sources get a few
     * seconds to find a copy before the song starts on the best YouTube has. A search still running
     * then carries on, and its answer is ready the next time the song plays.
     */
    private suspend fun chooseStream(song: SongItem): Result<ResolvedStream> = coroutineScope {
        val lookup = if (AppSettings.current.preferLossless) LosslessLibrary.lookup(song) else null
        val youtube = async { StreamResolver.resolve(song.id) }
        if (lookup == null) return@coroutineScope youtube.await()

        val flac = withTimeoutOrNull(FastLosslessGraceMs) {
            select<ResolvedStream?> {
                lookup.onAwait { found ->
                    found ?: youtube.await().getOrNull()?.takeIf { it.lossless }
                }
                youtube.onAwait { yt ->
                    val stream = yt.getOrNull()
                    if (stream?.lossless == true) stream
                    else withTimeoutOrNull(FastLosslessTailMs) { lookup.await() }
                }
            }
        }
        if (flac != null) {
            youtube.cancel()
            return@coroutineScope Result.success(flac)
        }
        val fromYouTube = youtube.await()
        if (fromYouTube.isSuccess) {
            if (fromYouTube.getOrNull()?.lossless != true && lookup.isCompleted) {
                withTimeoutOrNull(1) { lookup.await() }?.let { return@coroutineScope Result.success(it) }
            }
            return@coroutineScope fromYouTube
        }
        // YouTube has nothing to play: a copy that turns up late is still better than no song at all.
        withTimeoutOrNull(LosslessLookupMs) { lookup.await() }?.let { Result.success(it) } ?: fromYouTube
    }

    /** Starts [index] of [queue]. With shuffle on, everything after the chosen song is shuffled. */
    /** Plays [queue] from [index]; [startAtSeconds] picks up partway in (a handoff from the phone). */
    /**
     * Another device (the paired phone) playing in this player, the way a cast device does: its song
     * is the current one and its position the clock, so the bar, the player and the lyrics show it,
     * and the transport goes to it through [Remote.command]. Nothing is loaded or heard here, and no
     * listens are counted. Starting anything here ends it.
     */
    class Remote(
        val device: String,
        val command: (ConnectAction, Long?) -> Unit,
        /** A queue chosen here while the other device plays: it plays there, from the index. */
        val playThere: (queue: List<SongItem>, index: Int) -> Unit,
    )

    private var remote: Remote? = null
    private var remoteClock: Job? = null
    private val _remoteDevice = MutableStateFlow<String?>(null)

    /** The device whose playback this player shows, or null when it plays its own. */
    val remoteDevice: StateFlow<String?> = _remoteDevice.asStateFlow()

    /** Shows [queue] from [index] as the other device plays it, at [positionSeconds]. */
    fun mirror(source: Remote, queue: List<SongItem>, index: Int, positionSeconds: Double, playing: Boolean, jumped: Boolean) {
        val song = queue.getOrNull(index) ?: return
        if (remote == null) {
            loadJob?.cancel()
            skipJob?.cancel()
            stallJob?.cancel()
            upcomingPrepareJob?.cancel()
            automixEngine.stop()
            activeEngineIsAutomix = false
            mpv.stop()
            flushListen()
            listenSong = null
            loadedSongId = null
            pendingSeek = null
            unshuffled = null
        }
        remote = source
        _remoteDevice.value = source.device
        val duration = song.duration?.toDouble() ?: 0.0
        _state.update {
            it.copy(
                queue = queue,
                index = index,
                isLoading = false,
                isBuffering = false,
                isPlaying = playing,
                durationSeconds = duration,
                streamInfo = null,
                isLossless = false,
                isHiRes = false,
                bitDepth = null,
                sampleRate = null,
                sourceLabel = null,
                immersive = null,
                passthrough = false,
                error = null,
                seekGeneration = if (jumped) it.seekGeneration + 1 else it.seekGeneration,
            )
        }
        publishPosition(positionSeconds)
        remoteClock?.cancel()
        // The other device's clock, carried on here between its messages.
        if (playing) {
            remoteClock = scope.launch {
                var last = System.nanoTime()
                while (true) {
                    delay(200)
                    val now = System.nanoTime()
                    val next = _position.value + (now - last) / 1e9
                    publishPosition(if (duration > 0) next.coerceAtMost(duration) else next)
                    last = now
                }
            }
        }
    }

    /** Stops showing the other device; its song stays as this player's, paused where it was. */
    fun endMirror(): Boolean {
        remote ?: return false
        remote = null
        _remoteDevice.value = null
        remoteClock?.cancel()
        remoteClock = null
        _state.update { it.copy(isPlaying = false) }
        return true
    }

    /** The transport, sent to the other device while mirroring; false when this player plays its own. */
    private fun forward(action: ConnectAction, value: Long? = null): Boolean {
        val source = remote ?: return false
        source.command(action, value)
        return true
    }

    fun play(queue: List<SongItem>, index: Int, startAtSeconds: Double? = null) {
        val song = queue.getOrNull(index) ?: return
        // The other device is the one playing: what is chosen here plays there, as on a cast
        // device, and shows here once it reports back. "Play here" is how the music moves over.
        remote?.let { source ->
            _state.update { it.copy(queue = queue, index = index) }
            publishPosition(startAtSeconds ?: 0.0)
            source.playThere(queue, index)
            return
        }
        if (_state.value.shuffle) {
            unshuffled = queue
            val rest = queue.filterIndexed { i, _ -> i != index }.shuffled()
            _state.update { it.copy(queue = listOf(song) + rest, index = 0) }
        } else {
            unshuffled = null
            _state.update { it.copy(queue = queue, index = index) }
        }
        if (AppSettings.current.preferLossless) {
            scope.launch {
                queue.drop(index).take(8).forEach { LosslessLibrary.lookup(it) }
            }
        }
        load(_state.value.index, startAt = startAtSeconds?.takeIf { it > 0.5 })
    }

    private fun load(index: Int, startAt: Double? = null) {
        val song = _state.value.queue.getOrNull(index) ?: return
        // Something chosen here while the phone's song was showing: this PC plays now, the phone stops.
        remote?.let { source ->
            endMirror()
            source.command(ConnectAction.PAUSE, null)
        }
        if (song.id != retriedSongId) retriedSongId = null
        loadJob?.cancel()
        skipJob?.cancel()
        stallJob?.cancel()
        cancelAutomixHandoff()
        rebuffers = 0
        playingFromLibrary = false
        playingLossless = false
        upcomingPrepareJob?.cancel()
        automixEngine.stop()
        mpv.stop()
        flushListen()
        listenSong = song
        loadedSongId = null
        pendingSeek = null
        // Until the next track says what it is, nothing about this one's channels applies.
        sourceAudio = null
        fade = if (transitionSeconds() > 0.0 && !AppSettings.current.automix) 0.0 else 1.0
        _state.update {
            it.copy(
                index = index,
                isLoading = true,
                isBuffering = false,
                isPlaying = false,
                durationSeconds = song.duration?.toDouble() ?: 0.0,
                streamInfo = null,
                isLossless = false,
                isHiRes = false,
                bitDepth = null,
                sampleRate = null,
                sourceLabel = null,
                immersive = null,
                passthrough = false,
                error = null,
            )
        }
        publishPosition(startAt ?: 0.0)
        _buffered.value = 0.0
        // A new song starts on its own clock; video mode sets its offset again once it knows it.
        if (videoOffsetSec != 0.0) {
            videoOffsetSec = 0.0
            mpv.setProperty("audio-delay", "0")
        }
        // What Windows shows in its own panel and on the volume overlay.
        WindowsMediaSession.nowPlaying(song.title, song.artists.joinToString { it.name })
        loadJob = scope.launch {
            // A FLAC-page song is its own file: no video, no YouTube, nothing to look up.
            val direct = OpenFlacSongs.streamFor(song.id)
            // Watching rather than listening: the picture and its own sound track, into the surface.
            if (direct == null && _videoMode.value && videoSurface != null) {
                _videoAvailable.value = true
                // An album track has no picture of its own: the music video's picture is shown, and
                // the sound stays the song's — the video's own track can carry skits, a longer intro
                // or a radio edit.
                val videoId = runCatching { MusicVideoMatch.videoIdFor(song) }.getOrNull() ?: song.id
                // The video's own soundtrack, kept for lining the two up before it is swapped out.
                var videoSound: Pair<String, StreamHeaders>? = null
                var songSound: Pair<String, StreamHeaders>? = null
                StreamResolver.resolveVideo(videoId)
                    .map { video ->
                        if (videoId == song.id) return@map video
                        val sound = StreamResolver.resolve(song.id).getOrNull() ?: return@map video
                        videoSound = (video.audioUrl ?: video.videoUrl) to video.headers
                        songSound = sound.url to sound.headers
                        video.copy(audioUrl = sound.url, headers = video.headers.merge(sound.headers))
                    }
                    .onSuccess { video ->
                        println("Exhale video: playing ${video.quality} from ${video.clientName}")
                        ensureActive()
                        normalizationDb = 0.0
                        _state.update { it.copy(streamInfo = "Video · ${video.quality}") }
                        _videoAspect.value = video.aspect
                        _videoQualities.value = video.available
                        DesktopPrefs.recordPlayed(song)
                        loadedSongId = song.id
                        applyVolume()
                        // Started in step when this pair has been measured before; otherwise together,
                        // and lined up the moment the measurement lands.
                        val known = if (videoId == song.id) 0L else VideoAlignment.known(videoId, song.id)
                        videoOffsetSec = (known ?: 0L) / 1000.0
                        mpv.setProperty("audio-delay", videoOffsetSec.toString())
                        val start = (startAt ?: 0.0) + videoOffsetSec
                        mpv.loadVideo(video.videoUrl, video.audioUrl, video.headers, start.takeIf { it > 1.0 })
                        persistQueue()
                        val ownSound = videoSound
                        val itsSong = songSound
                        if (known == null && ownSound != null && itsSong != null) {
                            scope.launch {
                                val measured = VideoAlignment.offsetMs(videoId, song.id, ownSound.first, ownSound.second, itsSong.first, itsSong.second)
                                    ?: return@launch
                                println("Exhale video: $videoId starts its song ${measured} ms in")
                                if (_videoMode.value && loadedSongId == song.id) applyVideoOffset(measured / 1000.0)
                            }
                        }
                    }
                    .onFailure { error ->
                        if (error is CancellationException) throw error
                        // No video after all: fall back to the sound rather than stopping.
                        println("Exhale video: failed — ${error.message}")
                        _state.update { it.copy(error = error.message ?: "No video for this song") }
                        setVideoMode(false)
                    }
                return@launch
            }
            val pendingFlac = if (AppSettings.current.preferLossless) LosslessLibrary.lookup(song) else null
            val resolved = direct?.let { Result.success(it) } ?: chooseStream(song)
            resolved
                .onSuccess { stream ->
                    ensureActive()
                    val settings = AppSettings.current
                    val useAutomix = !_videoMode.value &&
                        !settings.exclusiveAudio &&
                        !(settings.dolbyPassthrough && isDolbyPassthroughMime(stream.mimeType))

                    normalizationDb = stream.loudnessDb?.let { (-it).coerceIn(-20.0, 0.0) } ?: 0.0
                    val isHiRes = stream.lossless && ((stream.sampleRate ?: 0) > 48_000 || (stream.bitDepth ?: 0) > 16 || stream.describe().contains("HI_RES", true))
                    _state.update {
                        it.copy(
                            streamInfo = stream.describe(),
                            isLossless = stream.lossless,
                            isHiRes = isHiRes,
                            bitDepth = stream.bitDepth,
                            sampleRate = stream.sampleRate,
                            sourceLabel = if (stream.lossless) "Sabrina's Basement" else stream.sourceLabel,
                        )
                    }
                    DesktopPrefs.recordPlayed(song)
                    loadedSongId = song.id
                    playingFromLibrary = stream.sourceLabel != null
                    playingLossless = stream.lossless
                    LosslessLibrary.announce(song.id.takeIf { playingFromLibrary })
                    applyVolume()
                    playingOriginalUrl = stream.url
                    if (useAutomix) {
                        activeEngineIsAutomix = true
                        val desktopStream = stream.copy(url = OpenFlac.fastUrl(stream.url)).toDesktopStream(song.id)
                        val startMs = ((startAt ?: 0.0) * 1000.0).roundToLong().coerceAtLeast(0L)
                        automixEngine.select(song, desktopStream, startMs, autoPlay = true)
                    } else {
                        activeEngineIsAutomix = false
                        mpv.load(OpenFlac.fastUrl(stream.url), stream.headers, startAt?.takeIf { it > 1.0 }, lossless = stream.lossless)
                    }
                    persistQueue()
                    prefetchNext(index)

                    // If started on lossy audio, wait for FLAC in background and seamlessly hot-swap
                    if (!stream.lossless && pendingFlac != null) {
                        scope.launch {
                            val flac = runCatching { pendingFlac.await() }.getOrNull()
                            if (flac != null && flac.lossless && loadedSongId == song.id) {
                                println("Exhale: hot-swapping to lossless FLAC stream from ${flac.sourceLabel}")
                                val curPos = _position.value
                                normalizationDb = flac.loudnessDb?.let { (-it).coerceIn(-20.0, 0.0) } ?: 0.0
                                val flacHiRes = flac.lossless && ((flac.sampleRate ?: 0) > 48_000 || (flac.bitDepth ?: 0) > 16 || flac.describe().contains("HI_RES", true))
                                _state.update {
                                    it.copy(
                                        streamInfo = flac.describe(),
                                        isLossless = true,
                                        isHiRes = flacHiRes,
                                        bitDepth = flac.bitDepth,
                                        sampleRate = flac.sampleRate,
                                        sourceLabel = "Sabrina's Basement",
                                    )
                                }
                                playingFromLibrary = flac.sourceLabel != null
                                playingLossless = true
                                LosslessLibrary.announce(song.id.takeIf { playingFromLibrary })
                                applyVolume()
                                playingOriginalUrl = flac.url
                                if (activeEngineIsAutomix) {
                                    val desktopFlac = flac.copy(url = OpenFlac.fastUrl(flac.url)).toDesktopStream(song.id)
                                    automixEngine.replaceCurrent(
                                        song,
                                        desktopFlac,
                                        (curPos * 1000.0).roundToLong().coerceAtLeast(0L),
                                        _state.value.isPlaying,
                                    )
                                } else {
                                    mpv.load(OpenFlac.fastUrl(flac.url), flac.headers, curPos.takeIf { it > 1.0 }, lossless = true)
                                }
                            }
                        }
                    }
                }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    // YouTube turning a song down is usually a passing check on this network, and
                    // walking down the queue straight away only asks it harder. One more go after a
                    // breath, before this song is given up on.
                    if (song.id != retriedSongId) {
                        retriedSongId = song.id
                        println("Exhale: no stream for ${song.id}, trying once more — ${error.message}")
                        delay(RetryNoStreamMs)
                        ensureActive()
                        StreamResolver.forget(song.id)
                        load(_state.value.index, startAt)
                        return@launch
                    }
                    println("Exhale: giving up on ${song.id} — ${error.message}")
                    _state.update { it.copy(isLoading = false, error = StreamResolver.explain(error, song.title)) }
                    scheduleAutoSkip()
                }
        }
    }

    /**
     * Switch what's playing between sound and picture. Turning it on only sets the intent — the player
     * puts a video surface on screen and hands its handle to [attachVideoSurface], because mpv can only
     * be told which window to draw into as it starts.
     */
    fun setVideoMode(on: Boolean) {
        if (_videoMode.value == on) return
        println("Exhale video: mode -> $on")
        _videoMode.value = on
        if (!on) {
            videoSurface = null
            rebuildMpv(null)
        }
    }

    /** The video surface is on screen: rebuild mpv against it and pick the song up where it was. */
    /**
     * The surface has gone — the player is collapsing, or the picture is being taken down. mpv must
     * be told: it is drawing into a window of the toolkit's that no longer exists, and a handle that
     * has been destroyed underneath it is not something to leave it holding.
     */
    fun detachVideoSurface(handle: Long) {
        if (videoSurface != handle || handle == 0L) return
        println("Exhale video: surface $handle gone")
        videoSurface = null
        if (_videoMode.value) rebuildMpv(null)
    }

    fun attachVideoSurface(handle: Long) {
        if (!_videoMode.value || videoSurface == handle || handle == 0L) return
        println("Exhale video: attaching surface $handle")
        videoSurface = handle
        rebuildMpv(handle)
    }

    /** Starts mpv again — drawing into [windowId], or into nothing — and resumes the song where it stood. */
    /** Which window mpv is currently drawing into, so it isn't rebuilt onto the one it already has. */
    @Volatile private var mpvWindowId: Long? = null

    private fun rebuildMpv(windowId: Long?) {
        if (mpvWindowId == windowId && loadedSongId != null) return
        mpvWindowId = windowId
        val resumeAt = _position.value
        val index = _state.value.index
        cancelAutomixHandoff()
        runCatching { mpv.close() }
        val nextListener = DeckListener()
        val nextMpv = Mpv(nextListener, windowId)
        nextListener.owner = nextMpv
        mpvListener = nextListener
        mpv = nextMpv
        // The new mpv knows none of the settings the old one had.
        appliedFilters = null
        appliedPassthrough = null
        appliedSpeed = null
        appliedPitchCorrection = null
        appliedProxy = null
        appliedGain = null
        appliedChannels = null
        appliedExclusive = null
        appliedResampler = null
        applyEngineSettings(AppSettings.current)
        audioDevice?.let { mpv.setProperty("audio-device", it) }
        if (index in _state.value.queue.indices) load(index, startAt = resumeAt)
    }

    /** One way out of the PC: mpv's name for it, and the name Windows gives it. */
    data class AudioOutput(val name: String, val description: String)

    /** The output chosen in the player bar for this session; null is Windows' default. */
    @Volatile private var audioDevice: String? = null

    /** Every output the active engine can play to, Windows' default first. */
    fun audioOutputs(): List<AudioOutput> =
        if (!_videoMode.value && !AppSettings.current.exclusiveAudio) {
            automixEngine.audioOutputs().map { (id, name) -> AudioOutput(id, name) }
        } else {
            runCatching {
                val list = org.json.JSONArray(mpv.getProperty("audio-device-list") ?: "[]")
                (0 until list.length()).mapNotNull { i ->
                    val entry = list.optJSONObject(i) ?: return@mapNotNull null
                    val name = entry.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    // Only the shared-mode WASAPI devices and "auto": the rest are the same speakers again.
                    if (name != "auto" && !name.startsWith("wasapi/")) return@mapNotNull null
                    AudioOutput(name, if (name == "auto") "Windows default" else entry.optString("description").ifBlank { name })
                }
            }.getOrDefault(emptyList())
        }

    fun currentAudioOutput(): String =
        if (!_videoMode.value && !AppSettings.current.exclusiveAudio) automixEngine.currentAudioOutput()
        else audioDevice ?: "auto"

    fun setAudioOutput(name: String) {
        audioDevice = name.takeUnless { it == "auto" }
        automixEngine.setAudioOutput(name)
        mpv.setProperty("audio-device", name)
    }

    /** Works out the next song's URL while this one plays, so pressing skip OR Automix starts it at once. */
    private fun prefetchNext(index: Int) {
        if (activeEngineIsAutomix) {
            if (_state.value.repeat == RepeatMode.ONE) {
                upcomingPrepareJob?.cancel()
                automixEngine.clearUpcoming()
                return
            }
            val nextIdx = nextQueueIndex(_state.value.copy(index = index))
            val next = nextIdx?.let { _state.value.queue.getOrNull(it) }
            if (next == null) {
                upcomingPrepareJob?.cancel()
                automixEngine.clearUpcoming()
                ensureAutoplayQueue()
                return
            }
            upcomingPrepareJob?.cancel()
            upcomingPrepareJob = scope.launch {
                val direct = OpenFlacSongs.streamFor(next.id)
                if (direct == null) {
                    runCatching { StreamResolver.warm(next.id) }
                    if (AppSettings.current.preferLossless) LosslessLibrary.lookup(next)
                }
                val stream = direct ?: chooseStream(next).getOrNull() ?: return@launch
                ensureActive()
                upcomingStreamMeta[next.id] = stream
                val desktopStream = stream.copy(url = OpenFlac.fastUrl(stream.url)).toDesktopStream(next.id)
                automixEngine.prepareNext(next, desktopStream)
            }
            return
        }
        val next = _state.value.queue.getOrNull(index + 1) ?: return
        if (OpenFlacSongs.isFlacId(next.id)) return
        scope.launch { runCatching { StreamResolver.warm(next.id) } }
        // Its lossless copy too, so it starts in FLAC the moment this song ends rather than waiting.
        if (AppSettings.current.preferLossless) LosslessLibrary.lookup(next)
    }

    /**
     * Play anything a home shelf shows. A song starts at once and its radio fills the queue in
     * behind it; albums, playlists and artists start from the queue YouTube hands back.
     */
    fun playItem(item: YTItem) {
        val endpoint = when (item) {
            is SongItem -> item.endpoint ?: WatchEndpoint(videoId = item.id)
            is AlbumItem -> WatchEndpoint(playlistId = item.playlistId)
            is PlaylistItem -> item.playEndpoint ?: WatchEndpoint(playlistId = item.id.removePrefix("VL"))
            is ArtistItem -> item.radioEndpoint ?: item.shuffleEndpoint ?: item.playEndpoint ?: return
        }
        if (item is SongItem) play(listOf(item), 0)

        queueJob?.cancel()
        queueJob = scope.launch {
            withContext(Dispatchers.IO) { YouTube.next(endpoint) }
                .onSuccess { result ->
                    if (result.items.isEmpty()) return@onSuccess
                    if (item is SongItem) {
                        // Only if the user hasn't moved on while the radio was loading.
                        if (_state.value.current?.id != item.id) return@onSuccess
                        val others = result.items.filterNot { it.id == item.id }
                        val rest = if (_state.value.shuffle) others.shuffled() else others
                        _state.update { it.copy(queue = listOf(item) + rest, index = 0) }
                        persistQueue()
                    } else {
                        play(result.items, result.currentIndex ?: 0)
                    }
                }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    if (item !is SongItem) _state.update { it.copy(error = error.message ?: "Couldn't start ${item.title}") }
                }
        }
    }

    /** An artist's station, for places that only know the artist's id. */
    fun playArtist(browseId: String) {
        queueJob?.cancel()
        queueJob = scope.launch {
            withContext(Dispatchers.IO) { YouTube.artist(browseId) }
                .onSuccess { page -> playItem(page.artist) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    _state.update { it.copy(error = error.message ?: "Couldn't start that artist") }
                }
        }
    }

    fun togglePlayPause() {
        if (forward(ConnectAction.TOGGLE)) return
        val current = _state.value
        val song = current.current ?: return
        if (current.isLoading) return
        // After a restore the queue is there but nothing is loaded yet: start where it was left.
        if (loadedSongId != song.id) {
            load(current.index, startAt = _position.value)
            return
        }
        if (activeEngineIsAutomix) {
            if (current.isPlaying) automixEngine.pause() else automixEngine.play()
            return
        }
        val nextPaused = current.isPlaying
        mpv.setPaused(nextPaused)
        if (crossfadeJob?.isActive == true) {
            incomingMpv?.setPaused(nextPaused)
        }
    }

    /** Fetch the picture again — a different quality was asked for — without losing the place. */
    fun refreshVideo() {
        val index = _state.value.index
        if (index in _state.value.queue.indices) load(index, startAt = _position.value)
    }

    fun seekTo(seconds: Double) {
        if (remote != null) {
            publishPosition(seconds)
            _state.update { it.copy(seekGeneration = it.seekGeneration + 1) }
            forward(ConnectAction.SEEK, (seconds * 1000).toLong().coerceAtLeast(0))
            return
        }
        val current = _state.value
        if (current.current == null) return
        publishPosition(seconds)
        _state.update { it.copy(seekGeneration = it.seekGeneration + 1) }
        if (loadedSongId != current.current?.id) return
        if (activeEngineIsAutomix) {
            automixEngine.seekTo((seconds * 1000.0).roundToLong().coerceAtLeast(0L))
            return
        }
        cancelAutomixHandoff()
        pendingSeekTargetSec = seconds
        pendingSeekUntilNanos = System.nanoTime() + 350_000_000L
        mpv.seekTo(seconds + videoOffsetSec)
    }

    /**
     * In video mode, how far into the video its song begins (see VideoAlignment): the song's sound is
     * delayed by this in mpv, and positions are reported on the song's clock. 0 for everything else.
     */
    @Volatile private var videoOffsetSec = 0.0

    /** Lines the playing video up with its song, once measured: sound delayed, picture moved on with it. */
    private fun applyVideoOffset(seconds: Double) {
        val change = seconds - videoOffsetSec
        if (kotlin.math.abs(change) < 0.05) return
        videoOffsetSec = seconds
        mpv.setProperty("audio-delay", seconds.toString())
        // The picture jumps on by the change, so the song carries on from where it was heard.
        mpv.seekTo(_position.value + seconds)
    }

    fun seekBy(deltaSeconds: Double) {
        val current = _state.value
        val limit = current.durationSeconds.takeIf { it > 0 } ?: Double.MAX_VALUE
        seekTo((_position.value + deltaSeconds).coerceIn(0.0, limit))
    }

    fun next() {
        if (forward(ConnectAction.NEXT)) return
        val current = _state.value
        when {
            current.index + 1 < current.queue.size -> load(current.index + 1)
            current.repeat == RepeatMode.ALL && current.queue.isNotEmpty() -> load(0)
            (AppSettings.current.autoplay || AppSettings.current.automix) && current.current != null -> {
                val seed = current.current!!
                autoplayJob?.cancel()
                autoplayJob = scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        YouTube.next(WatchEndpoint(videoId = seed.id), followAutomixPreview = true)
                    }.getOrNull()
                    val existingIds = _state.value.queue.mapTo(HashSet()) { it.id }
                    val additions = result?.items.orEmpty().filter { it.id !in existingIds }.let {
                        if (_state.value.shuffle) it.shuffled() else it
                    }
                    if (additions.isNotEmpty()) {
                        val nextIdx = _state.value.queue.size
                        _state.update { it.copy(queue = it.queue + additions) }
                        persistQueue()
                        load(nextIdx)
                    } else {
                        _state.update { it.copy(isPlaying = false) }
                        publishPosition(0.0)
                        _buffered.value = 0.0
                    }
                }
            }
            else -> {
                _state.update { it.copy(isPlaying = false) }
                publishPosition(0.0)
                _buffered.value = 0.0
            }
        }
    }

    fun toggleAutomix() {
        AppSettings.update { it.copy(automix = !it.automix) }
    }

    fun previous() {
        if (forward(ConnectAction.PREVIOUS)) return
        val current = _state.value
        // Like every music player: past the first few seconds, "previous" restarts the song.
        if (_position.value > 3.0 || !current.hasPrevious) {
            seekTo(0.0)
        } else {
            load(current.index - 1)
        }
    }

    /** Jump to a song already in the queue. */
    fun skipTo(index: Int) {
        if (forward(ConnectAction.SKIP_TO, (index - _state.value.index).toLong())) return
        if (index in _state.value.queue.indices) load(index)
    }

    private fun onTrackEnded() {
        if (_sleepAtEndOfSong.value) {
            _sleepAtEndOfSong.value = false
            if (activeEngineIsAutomix) automixEngine.pause()
            _state.update { it.copy(isPlaying = false) }
            return
        }
        if (_state.value.repeat == RepeatMode.ONE) load(_state.value.index) else next()
    }

    /** Menu → Start radio: the song keeps playing and everything after it becomes its radio. */
    fun startRadio(song: SongItem) {
        queueJob?.cancel()
        queueJob = scope.launch {
            withContext(Dispatchers.IO) { YouTube.next(WatchEndpoint(videoId = song.id)) }
                .onSuccess { result ->
                    if (_state.value.current?.id != song.id) return@onSuccess
                    val rest = result.items.filterNot { it.id == song.id }
                    _state.update { it.copy(queue = listOf(song) + (if (it.shuffle) rest.shuffled() else rest), index = 0) }
                    persistQueue()
                }
        }
    }

    /** Puts [song] straight after the one playing. */
    fun playNext(song: SongItem) {
        val current = _state.value
        if (current.current == null) {
            play(listOf(song), 0)
            return
        }
        val queue = current.queue.toMutableList().apply { add(current.index + 1, song) }
        _state.update { it.copy(queue = queue) }
        persistQueue()
        if (activeEngineIsAutomix) prefetchNext(current.index)
    }

    /** Onto the end of the queue. With nothing playing it simply starts. */
    fun addToQueue(songs: List<SongItem>) {
        if (songs.isEmpty()) return
        val current = _state.value
        if (current.current == null) {
            play(songs, 0)
            return
        }
        _state.update { it.copy(queue = it.queue + songs) }
        persistQueue()
        if (activeEngineIsAutomix) prefetchNext(_state.value.index)
    }

    fun addToQueue(song: SongItem) = addToQueue(listOf(song))

    /** A whole album or playlist straight after the song playing, in its own order. */
    fun playNext(songs: List<SongItem>) {
        if (songs.isEmpty()) return
        val current = _state.value
        if (current.current == null) {
            play(songs, 0)
            return
        }
        val queue = current.queue.toMutableList().apply { addAll(current.index + 1, songs) }
        _state.update { it.copy(queue = queue) }
        persistQueue()
        if (activeEngineIsAutomix) prefetchNext(current.index)
    }

    /**
     * Takes one song out. Removing the song playing moves on to the next; removing one before it keeps
     * the same song playing, since the index it sits at has shifted.
     */
    fun removeFromQueue(index: Int) {
        val current = _state.value
        if (index !in current.queue.indices) return
        val queue = current.queue.toMutableList().apply { removeAt(index) }
        when {
            queue.isEmpty() -> {
                automixEngine.stop()
                activeEngineIsAutomix = false
                mpv.stop()
                loadedSongId = null
                _state.update { it.copy(queue = emptyList(), index = -1, isPlaying = false, isLoading = false) }
            }
            index < current.index -> _state.update { it.copy(queue = queue, index = it.index - 1) }
            index > current.index -> {
                if (index == incomingSongIndex) cancelAutomixHandoff()
                _state.update { it.copy(queue = queue) }
                if (activeEngineIsAutomix) prefetchNext(current.index)
            }
            else -> {
                // The song playing: hold its place and start whatever fell into it.
                _state.update { it.copy(queue = queue, index = index.coerceAtMost(queue.size - 1)) }
                if (AppSettings.current.preferLossless) {
                    scope.launch {
                        queue.drop(index).take(8).forEach { LosslessLibrary.lookup(it) }
                    }
                }
                load(_state.value.index)
            }
        }
        persistQueue()
    }

    /** Drags a song to another place in the queue, keeping whatever is playing playing. */
    fun moveInQueue(from: Int, to: Int) {
        val current = _state.value
        if (from !in current.queue.indices || to !in current.queue.indices || from == to) return
        val queue = current.queue.toMutableList()
        val song = queue.removeAt(from)
        queue.add(to, song)
        val index = when (current.index) {
            from -> to
            in (minOf(from, to))..(maxOf(from, to)) -> if (from < to) current.index - 1 else current.index + 1
            else -> current.index
        }
        val finalIdx = index.coerceIn(0, queue.size - 1)
        _state.update { it.copy(queue = queue, index = finalIdx) }
        persistQueue()
        if (activeEngineIsAutomix) prefetchNext(finalIdx)
    }

    /** Everything after the song playing, gone. */
    fun clearUpNext() {
        val current = _state.value
        if (current.index < 0 || current.index >= current.queue.size - 1) return
        _state.update { it.copy(queue = it.queue.take(it.index + 1)) }
        persistQueue()
        if (activeEngineIsAutomix) prefetchNext(current.index)
    }

    /** Menu → Sleep timer. Null turns it off; 0 means "at the end of this song". */
    fun setSleepTimer(minutes: Int?) {
        sleepJob?.cancel()
        _sleepAt.value = null
        _sleepAtEndOfSong.value = false
        when {
            minutes == null -> Unit
            minutes <= 0 -> _sleepAtEndOfSong.value = true
            else -> {
                _sleepAt.value = System.currentTimeMillis() + minutes * 60_000L
                sleepJob = scope.launch {
                    delay(minutes * 60_000L)
                    if (_state.value.isPlaying) togglePlayPause()
                    _sleepAt.value = null
                }
            }
        }
    }

    /**
     * Moves past a song that wouldn't play, but not forever. With YouTube refusing this network every
     * song fails the same way, and each one asked for is one more request to the thing doing the
     * refusing. After a few in a row it stops and says so.
     */
    private fun scheduleAutoSkip() {
        if (!AppSettings.current.autoSkipOnError || !_state.value.hasNext) return
        if (++failuresInARow > MaxFailuresInARow) {
            failuresInARow = 0
            _state.update { it.copy(isPlaying = false, error = "Several songs in a row wouldn't play, so playback stopped. Try again in a few minutes.") }
            return
        }
        skipJob?.cancel()
        skipJob = scope.launch {
            delay(1_500)
            next()
        }
    }

    fun toggleShuffle() {
        val current = _state.value
        val song = current.current
        if (!current.shuffle) {
            unshuffled = current.queue
            val rest = current.queue.filterIndexed { i, _ -> i != current.index }.shuffled()
            _state.update { it.copy(shuffle = true, queue = listOfNotNull(song) + rest, index = if (song != null) 0 else -1) }
        } else {
            val original = unshuffled
            val originalIndex = original?.indexOfFirst { it.id == song?.id } ?: -1
            _state.update {
                if (original != null && originalIndex >= 0) it.copy(shuffle = false, queue = original, index = originalIndex)
                else it.copy(shuffle = false)
            }
            unshuffled = null
        }
        persistQueue()
        if (activeEngineIsAutomix) prefetchNext(_state.value.index)
    }

    fun cycleRepeat() {
        _state.update { it.copy(repeat = RepeatMode.entries[(it.repeat.ordinal + 1) % RepeatMode.entries.size]) }
        if (activeEngineIsAutomix) prefetchNext(_state.value.index)
    }

    private var volumeBeforeMute = 100

    fun setVolume(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        _state.update { it.copy(volume = clamped) }
        applyVolume()
        volumeSaveJob?.cancel()
        volumeSaveJob = scope.launch {
            delay(500)
            if (AppSettings.current.rememberVolume) DesktopPrefs.volume = clamped
        }
    }

    fun toggleMute() {
        val current = _state.value.volume
        if (current > 0) {
            volumeBeforeMute = current
            setVolume(0)
        } else {
            setVolume(volumeBeforeMute.coerceAtLeast(10))
        }
    }

    private fun persistQueue() {
        if (!AppSettings.current.persistentQueue) return
        val current = _state.value
        runCatching { DesktopPrefs.saveQueue(current.queue, current.index, _position.value) }
    }

    /** "Resume where you left off": the queue comes back paused, and play picks it up at the same second. */
    private fun restoreQueue() {
        if (!AppSettings.current.persistentQueue) return
        val saved = DesktopPrefs.savedQueue() ?: return
        _state.update {
            it.copy(
                queue = saved.songs,
                index = saved.index,
                durationSeconds = saved.songs[saved.index].duration?.toDouble() ?: 0.0,
            )
        }
        publishPosition(saved.positionSeconds)
    }

    /** Writes down how long the song that's ending was heard, if it was heard long enough to count. */
    private fun flushListen(immediately: Boolean = false) {
        val song = listenSong ?: return
        val heard = listenedMs
        listenSong = null
        listenedMs = 0L
        lastListenTick = 0L
        if (heard < ListeningLog.MinimumListenMs) return
        if (immediately) ListeningLog.record(song, heard) else scope.launch(Dispatchers.IO) { ListeningLog.record(song, heard) }
    }

    override fun close() {
        flushListen(immediately = true)
        persistQueue()
        loadJob?.cancel()
        autoplayJob?.cancel()
        cancelAutomixHandoff()
        MediaKeys.stop()
        upcomingPrepareJob?.cancel()
        runCatching { automixEngine.close() }
        runCatching { standbyMpv?.close() }
        standbyMpv = null
        mpv.close()
    }

    private companion object {
        /** Fast grace window for local/cached lossless before starting YouTube immediately (load() hot-swaps late FLAC). */
        const val FastLosslessGraceMs = 1_200L
        const val FastLosslessTailMs = 450L
        /** Fallback wait when YouTube fails to resolve. */
        const val LosslessLookupMs = 4_000L
        const val StallMs = 20_000L
        const val LosslessStallMs = 25_000L
        const val MaxRebuffers = 3
        const val MaxCushionSeconds = 12.0
        const val MaxFailuresInARow = 4
        const val RetryNoStreamMs = 3_000L
    }
}
