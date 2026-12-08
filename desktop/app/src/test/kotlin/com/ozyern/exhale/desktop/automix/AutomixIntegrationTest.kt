package com.ozyern.exhale.desktop.automix

import com.ozyern.exhale.desktop.data.EqualizerPresets
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AutomixIntegrationTest {

    private fun synthesize120BpmMono(sampleRate: Int, seconds: Double): FloatArray {
        val total = (sampleRate * seconds).toInt()
        val out = FloatArray(total)
        val beatPeriod = 0.5 // 120 BPM = 2 beats per second
        for (i in 0 until total) {
            val t = i.toDouble() / sampleRate
            val inBeat = t % beatPeriod
            val beatIdx = (t / beatPeriod).toInt()
            val accent = if (beatIdx % 4 == 0) 1.0 else 0.72
            val kickEnv = exp(-inBeat * 24.0)
            val kick = sin(2.0 * PI * 60.0 * inBeat) * kickEnv * 0.75 * accent
            val pad = sin(2.0 * PI * 220.0 * t) * 0.14 + sin(2.0 * PI * 330.0 * t) * 0.08
            out[i] = (kick + pad).toFloat().coerceIn(-0.95f, 0.95f)
        }
        return out
    }

    @Test
    fun `native libraries and ONNX models load cleanly`() {
        DesktopAnalysisRuntime.ensureStarted()
        assertTrue(DesktopAnalysisRuntime.available, "sonara_analysis.dll should be loaded")
        assertTrue(TrackFeatures.available, "Native TrackFeatures should be available")
        assertTrue(MelSpectrogram.available, "Native MelSpectrogram should be available")
        assertTrue(LoopMixRenderer.available, "Native LoopMixRenderer should be available")

        DesktopAutomixModels.manager.inspect()
        val deadline = System.currentTimeMillis() + 10_000L
        while (DesktopAutomixModels.manager.state.value == DesktopAutomixModelState.NotInstalled &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(25)
        }
        val modelState = DesktopAutomixModels.manager.state.value
        assertTrue(
            modelState is DesktopAutomixModelState.Ready,
            "Bundled ONNX models should inspect as Ready, got $modelState",
        )
    }

    @Test
    fun `native feature analyzer detects 120 bpm and energy curve`() {
        DesktopAnalysisRuntime.ensureStarted()
        val rate = TrackFeatures.sampleRate.toInt()
        val duration = 36.0
        val mono = synthesize120BpmMono(rate, duration)
        val features = TrackFeatures.analyze(mono, duration)
        assertNotNull(features, "TrackFeatures.analyze returned null")
        assertTrue(features.bpm in 115.0..125.0 || features.bpm in 57.5..62.5, "Expected ~120 BPM (or half-time), got ${features.bpm}")
        assertTrue(features.downbeats.isNotEmpty(), "Expected downbeats to be populated")
        assertTrue(features.energyCurve.isNotEmpty(), "Expected energyCurve to be populated")
    }

    @Test
    fun `onnx BeatTracker and VocalTracker run inference on bundled models`() {
        DesktopAnalysisRuntime.ensureStarted()
        val beatPath = DesktopAutomixModels.manager.path(BeatTracker.MODEL_ASSET)
        val vocalPath = DesktopAutomixModels.manager.path(VocalTracker.MODEL_ASSET)

        val beatTracker = BeatTracker({ beatPath }, { 2 })
        val mono22k = synthesize120BpmMono(MelSpectrogram.sampleRate.toInt(), 20.0)
        val grid = beatTracker.track(mono22k)
        assertNotNull(grid, "BeatTracker.track should return a valid Grid")
        assertTrue(grid.beats.size >= 8, "Expected >= 8 detected beats, got ${grid.beats.size}")
        assertTrue(grid.bpm > 40.0, "Expected valid BPM from ONNX BeatTracker, got ${grid.bpm}")

        val vocalTracker = VocalTracker({ vocalPath }, { 2 })
        val vocalMono = synthesize120BpmMono(22_050, 12.0)
        val mask = vocalTracker.track(vocalMono, vocalMono, 22_050.0)
        assertNotNull(mask, "VocalTracker.track should return vocal probability frames")
        assertTrue(mask.isNotEmpty(), "Expected non-empty vocal mask")
    }

    @Test
    fun `planner and native LoopMixRenderer produce non-silent blended audio`() {
        DesktopAnalysisRuntime.ensureStarted()
        val dur = 180.0
        val outBeats = (0..350).map { it * 0.5 }
        val outDownbeats = outBeats.filterIndexed { idx, _ -> idx % 4 == 0 }
        val inBeats = (0..350).map { it * 0.48 } // ~125 BPM
        val inDownbeats = inBeats.filterIndexed { idx, _ -> idx % 4 == 0 }
        val energy = (0 until 240).map { i -> EnergySample(i * (dur / 240.0), 0.7) }
        val vocalWindows = listOf(CurveWindow(0.0, 10.0, FloatArray(1800) { 0f }))
        val levelWindows = listOf(CurveWindow(0.0, 10.0, FloatArray(1800) { 0.8f }))

        val outAnalysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = "track-out",
            duration = dur,
            bpm = 120.0,
            beatInterval = 0.5,
            beatConfidence = 0.92,
            downbeats = outDownbeats,
            energyCurve = energy,
            headBeats = BeatSide(outBeats, outDownbeats, 120.0, 0.92),
            tailBeats = BeatSide(outBeats, outDownbeats, 120.0, 0.92),
            vocalWindows = vocalWindows,
            levelWindows = levelWindows,
        )
        val inAnalysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = "track-in",
            duration = dur,
            bpm = 125.0,
            beatInterval = 0.48,
            beatConfidence = 0.92,
            downbeats = inDownbeats,
            energyCurve = energy,
            headBeats = BeatSide(inBeats, inDownbeats, 125.0, 0.92),
            tailBeats = BeatSide(inBeats, inDownbeats, 125.0, 0.92),
            vocalWindows = vocalWindows,
            levelWindows = levelWindows,
        )

        val plan = planTransition(
            analysis = outAnalysis,
            nextAnalysis = inAnalysis,
            currentTrack = TransitionTrackInfo("track-out", 180_000L, "Song A", "Artist A"),
            nextTrack = TransitionTrackInfo("track-in", 180_000L, "Song B", "Artist B"),
            currentTime = 140.0,
            duration = dur,
            fadeSeconds = 8.0,
            mode = CrossfadeMode.SMART,
            advanced = true,
            mixWindow = true,
        )
        assertTrue(!plan.blocked, "Expected unblocked Automix plan: ${plan.reason}")
        assertTrue(plan.transitionEnd > plan.transitionStart, "Expected positive transition span")

        val outFilter = TransitionFilter().apply { configure(2, 48_000) }
        val inFilter = TransitionFilter().apply { configure(2, 48_000) }
        val gains = FloatArray(2)
        DesktopTransitionRide.gains(plan, 0.5f, gains)
        DesktopTransitionRide.aim(plan, 0.5f, outFilter, inFilter)
        outFilter.advance()
        inFilter.advance()
        assertTrue(gains[0] > 0f && gains[1] > 0f, "Both transition gains should be active mid-blend")

        val why = StringBuilder()
        val loopPlan = LoopMix.plan(
            out = outAnalysis,
            outDuration = dur,
            inn = inAnalysis,
            inDuration = dur,
            earliestOutSec = 135.0,
            why = why,
        )
        assertNotNull(loopPlan, "LoopMix.plan should plan an instrumental loop mix: $why")

        val sr = 44_100
        val session = LoopMixSession.build(
            plan = loopPlan,
            outId = "track-out",
            inId = "track-in",
            sampleRate = sr,
            inLevel = 1f,
        ) { side, from, to ->
            val lenSec = (to - from + 0.25).coerceAtLeast(1.0)
            val mono = synthesize120BpmMono(sr, lenSec)
            LoopRegion(mono, mono.copyOf(), from)
        }
        assertNotNull(session, "LoopMixSession.build should initialize native Signalsmith renderer")
        try {
            val interleaved = FloatArray(1024 * 2)
            var peak = 0f
            var frame = session.renderer.firstFrame()
            val endFrame = (sr * 2).toLong()
            while (frame < endFrame) {
                session.renderer.render(frame, interleaved, 0, 1024)
                val blockPeak = interleaved.maxOfOrNull { abs(it) } ?: 0f
                if (blockPeak > peak) peak = blockPeak
                frame += 1024
            }
            assertTrue(peak > 0.01f, "Native LoopMixRenderer should render non-silent audio, peak=$peak")
        } finally {
            session.close()
        }
    }

    @Test
    fun `dsp equalizer and wsola tempo process cleanly`() {
        val sr = 48_000
        val eq = DesktopEqualizer().apply {
            configure(2, sr)
            setTuning(true, EqualizerPresets.presets.getValue("Bass boost"))
        }
        val signal = FloatArray(2048) { idx -> sin(2.0 * PI * 60.0 * (idx / 2) / sr).toFloat() * 0.5f }
        eq.process(signal, signal.size)
        assertTrue(signal.any { abs(it) > 0.01f }, "Equalizer output should contain audio")

        val speed = DesktopAudioSpeed(2, sr).apply { this.speed = 1.08f }
        val longSignal = FloatArray(sr * 2) { idx -> sin(2.0 * PI * 220.0 * (idx / 2) / sr).toFloat() * 0.3f }
        val stretched = speed.process(longSignal, longSignal.size)
        assertTrue(speed.outputCount > 0 && stretched.isNotEmpty(), "WSOLA should produce output frames")
        assertEquals(0, speed.outputCount % 2, "Stereo output sample count must stay frame-aligned")
    }
}
