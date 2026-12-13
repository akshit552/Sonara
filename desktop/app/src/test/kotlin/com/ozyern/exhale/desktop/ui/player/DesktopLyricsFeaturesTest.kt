/*
 * Exhale Project Original (2026)
 * ozyern (github.com/ozyern)
 * Licensed Under GPL-3.0 | see git history for contributors
 */

package com.ozyern.exhale.desktop.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import com.ozyern.exhale.desktop.data.LocalSettings
import com.ozyern.exhale.desktop.data.Settings
import com.ozyern.exhale.desktop.lyrics.DesktopLyricClock
import com.ozyern.exhale.desktop.lyrics.DesktopLyricClockReading
import com.ozyern.exhale.desktop.lyrics.DesktopRomanizer
import com.ozyern.exhale.desktop.lyrics.PositionReading
import kotlinx.coroutines.flow.MutableStateFlow
import com.ozyern.exhale.desktop.lyrics.LyricLine
import com.ozyern.exhale.desktop.lyrics.LyricWord
import com.ozyern.exhale.desktop.lyrics.Lyrics
import com.ozyern.exhale.desktop.lyrics.LyricsParser
import com.ozyern.exhale.desktop.lyrics.LyricsRepository
import com.ozyern.exhale.desktop.ui.ExhaleTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DesktopLyricsFeaturesTest {
    @Test
    fun romanizerHandlesMultipleScripts() {
        assertEquals("saranghae", DesktopRomanizer.romanize("사랑해"))
        assertEquals("arigatou", DesktopRomanizer.romanize("ありがとう"))
        assertNotNull(DesktopRomanizer.romanize("नमस्ते"))
        assertNotNull(DesktopRomanizer.romanize("привет"))
        assertNull(DesktopRomanizer.romanize("already latin text"))
    }

    @Test
    fun customLyricsRoundTripAndTtmlMetadata() {
        val raw = "[00:05.00]First line\n[00:10.50]Second line"
        val parsed = LyricsRepository.lyricsFromRaw(raw, "Custom")
        assertTrue(parsed is Lyrics.Synced)
        val synced = parsed as Lyrics.Synced
        assertEquals(2, synced.lines.size)
        assertEquals(5_000L, synced.lines[0].timeMs)
        assertEquals("First line", synced.lines[0].text)

        val formatted = LyricsRepository.toRawText(synced)
        assertTrue(formatted.contains("[00:05.00]First line"))
        assertTrue(formatted.contains("[00:10.50]Second line"))

        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" xmlns:itunes="http://itunes.apple.com/lyric-ttml-extensions">
              <head>
                <metadata>
                  <itunes:translations>
                    <itunes:translation xml:lang="en">
                      <itunes:text for="L1">I love you</itunes:text>
                    </itunes:translation>
                  </itunes:translations>
                  <itunes:transliterations>
                    <itunes:transliteration xml:lang="ko-Latn">
                      <itunes:text for="L1">saranghae</itunes:text>
                    </itunes:transliteration>
                  </itunes:transliterations>
                </metadata>
              </head>
              <body>
                <div>
                  <p begin="00:01.000" end="00:04.000" ttm:agent="v2" itunes:key="L1">
                    <span begin="00:01.000" end="00:04.000">사랑해</span>
                  </p>
                </div>
              </body>
            </tt>
        """.trimIndent()
        val ttmlLines = LyricsParser.parse(ttml)
        assertEquals(1, ttmlLines.size)
        assertEquals("v2", ttmlLines[0].agent)
        assertEquals("saranghae", ttmlLines[0].romanizedText)
        assertEquals("I love you", ttmlLines[0].translationText)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderMelodyAndOtherStylesWithoutCrash() {
        val sample = Lyrics.Synced(
            lines = listOf(
                LyricLine(
                    timeMs = 1_000L,
                    text = "Music you feel tonight",
                    words = listOf(
                        LyricWord("Music ", 1_000L, 1_600L),
                        LyricWord("you ", 1_600L, 2_000L),
                        LyricWord("feel ", 2_000L, 2_600L),
                        LyricWord("tonight", 2_600L, 3_600L),
                    ),
                    wordSynced = true,
                    romanizedText = "myoo-zik yoo feel too-nite",
                    translationText = "Translated test line",
                ),
                LyricLine(
                    timeMs = 4_000L,
                    text = "Every word along the curve",
                    words = listOf(
                        LyricWord("Every ", 4_000L, 4_500L),
                        LyricWord("word ", 4_500L, 5_000L),
                        LyricWord("along ", 5_000L, 5_600L),
                        LyricWord("the ", 5_600L, 5_900L),
                        LyricWord("curve", 5_900L, 6_800L),
                    ),
                    wordSynced = true,
                    agent = "v2",
                ),
            ),
            source = "Test",
            wordLevel = true,
        )

        val outDir = System.getenv("EXHALE_RENDER_DIR")?.takeIf { it.isNotBlank() }?.let(::File)
        outDir?.mkdirs()

        for (style in listOf("MELODY", "APPLE_V2", "STAR_CRAWL", "KARAOKE", "GLOW", "SLIDE")) {
            val s = Settings(
                lyricsStyle = style,
                lyricsRomanize = true,
                lyricsShowTranslation = true,
                lyricsGlow = true,
                lyricsBlur = true,
            )
            val pos = mutableLongStateOf(2_250L)
            val reading = MutableStateFlow(PositionReading(2_000L, 0L))
            val scene = ImageComposeScene(960, 640, Density(1f)) {
                CompositionLocalProvider(LocalSettings provides s) {
                    ExhaleTheme(s, null) {
                        Box(Modifier.fillMaxSize().background(Color(0xFF141118))) {
                            LyricsPanel(
                                lyrics = sample,
                                position = pos,
                                onSeek = {},
                                modifier = Modifier.fillMaxSize(),
                                isPlaying = true,
                                romanize = true,
                                positionReading = reading,
                                seekGeneration = 1,
                                trackKey = "test-song",
                            )
                        }
                    }
                }
            }
            repeat(10) { i ->
                val ms = 2_000L + i * 80L
                pos.longValue = ms
                reading.value = PositionReading(ms, i * 16_000_000L)
                scene.render(i * 16_000_000L)
            }
            val img = scene.render(11 * 16_000_000L)
            assertTrue(img.width == 960 && img.height == 640)
            if (outDir != null) {
                File(outDir, "lyrics-$style.png").writeBytes(img.encodeToData()!!.bytes)
            }
            scene.close()
        }
    }

    @Test
    fun lyricClockSteersSmoothlyAcrossJitterAndGlidesOnSeek() {
        val clock = DesktopLyricClock(1_000L)
        var prev = Double.NEGATIVE_INFINITY
        // Simulate 16ms frames with 100ms stale/jittered audio engine reports.
        val jitter = longArrayOf(0L, 12L, -18L, 25L, -10L, 8L, -15L, 5L, 0L, 10L)
        for (frameIdx in 0 until 60) {
            val nowMs = frameIdx * 16.0
            val reportBucket = frameIdx / 6
            val basePos = 1_000L + reportBucket * 96L
            val reportPos = basePos + jitter[reportBucket % jitter.size]
            val reading = DesktopLyricClockReading(
                positionMs = reportPos,
                sampledAtMs = reportBucket * 96.0,
                discontinuity = 1L,
                isPlaying = true,
            )
            val displayed = clock.frame(nowMs, reading)
            if (prev.isFinite()) {
                assertTrue("clock stepped backwards ($prev -> $displayed at $nowMs)", displayed >= prev)
                val step = displayed - prev
                assertTrue("clock stalled ($step ms) on frame $frameIdx", step > 4.0)
                assertTrue("clock jumped too abruptly ($step ms) on frame $frameIdx", step < 30.0)
            }
            prev = displayed
        }

        // Seeking +800ms (within GLIDE_MAX_MS) should glide monotonically across multiple frames, not snap.
        val beforeSeek = prev
        val seekFirst = clock.frame(
            nowMs = 60 * 16.0,
            reading = DesktopLyricClockReading(
                positionMs = 2_800L,
                sampledAtMs = 60 * 16.0,
                discontinuity = 2L,
                isPlaying = true,
            ),
        )
        assertTrue("seek should glide instead of jumping immediately", seekFirst < beforeSeek + 400.0)
        val seekMid = clock.frame(
            nowMs = 60 * 16.0 + 130.0,
            reading = DesktopLyricClockReading(
                positionMs = 2_930L,
                sampledAtMs = 60 * 16.0 + 130.0,
                discontinuity = 2L,
                isPlaying = true,
            ),
        )
        assertTrue("glide midpoint should progress toward seek target", seekMid > seekFirst && seekMid < 2_920.0)
    }

    @Test
    fun lyricClockAdaptsImmediatelyToPlaybackSpeedChanges() {
        val clock = DesktopLyricClock(5_000L)
        // Normal 1.0x warm-up
        for (i in 0 until 10) {
            clock.frame(
                nowMs = i * 16.0,
                reading = DesktopLyricClockReading(
                    positionMs = 5_000L + i * 16L,
                    sampledAtMs = i * 16.0,
                    discontinuity = 1L,
                    isPlaying = true,
                    playbackSpeed = 1.0,
                ),
            )
        }
        val atSwitchStart = clock.displayedMs
        // Switch immediately to 1.5x without waiting for outlier rejections
        val afterFastFrame = clock.frame(
            nowMs = 10 * 16.0,
            reading = DesktopLyricClockReading(
                positionMs = 5_144L,
                sampledAtMs = 9 * 16.0,
                discontinuity = 1L,
                isPlaying = true,
                playbackSpeed = 1.5,
            ),
        )
        val deltaFast = afterFastFrame - atSwitchStart
        assertTrue("1.5x speed should advance ~24ms/frame, got $deltaFast", deltaFast in 20.0..28.0)

        // Switch immediately to 0.75x
        val afterSlowFrame = clock.frame(
            nowMs = 11 * 16.0,
            reading = DesktopLyricClockReading(
                positionMs = 5_168L,
                sampledAtMs = 10 * 16.0,
                discontinuity = 1L,
                isPlaying = true,
                playbackSpeed = 0.75,
            ),
        )
        val deltaSlow = afterSlowFrame - afterFastFrame
        assertTrue("0.75x speed should advance ~12ms/frame, got $deltaSlow", deltaSlow in 9.0..15.0)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun melodyRibbonZeroGapTransitionsAndFrameBudget() {
        // Construct dense contiguous word transitions (endMs == next.startMs, matching LRC/TTML word boundaries)
        // followed by a 3-second instrumental gap.
        val contiguousLines = listOf(
            LyricLine(
                timeMs = 3_000L,
                text = "Sajna ve sajna ve sajna",
                words = listOf(
                    LyricWord("Sajna", 3_000L, 3_470L),
                    LyricWord("ve,", 3_470L, 4_030L),
                    LyricWord("Sajna", 4_030L, 4_700L),
                    LyricWord("ve,", 4_700L, 5_150L),
                    LyricWord("Sajna", 5_150L, 5_650L),
                ),
                wordSynced = true,
            ),
            LyricLine(
                timeMs = 9_000L,
                text = "Rakhna ve rakhna",
                words = listOf(
                    LyricWord("Rakhna", 9_000L, 9_550L),
                    LyricWord("ve,", 9_550L, 10_100L),
                    LyricWord("rakhna", 10_100L, 10_700L),
                ),
                wordSynced = true,
            ),
        )
        lateinit var builtRibbon: MelodyRibbon
        val reading = MutableStateFlow(PositionReading(3_000L, 0L))
        val pos = mutableLongStateOf(3_000L)
        val s = Settings(lyricsStyle = "MELODY", lyricsGlow = true)
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            val measurer = rememberTextMeasurer()
            builtRibbon = buildRibbon(
                lines = contiguousLines,
                measurer = measurer,
                style = TextStyle(fontWeight = FontWeight.Bold, fontSize = 26.sp),
                width = 1280f,
                density = Density(1f),
            )
            CompositionLocalProvider(LocalSettings provides s) {
                ExhaleTheme(s, null) {
                    Box(Modifier.fillMaxSize().background(Color(0xFF141118))) {
                        LyricsPanel(
                            lyrics = Lyrics.Synced(contiguousLines, source = "Test", wordLevel = true),
                            position = pos,
                            onSeek = {},
                            modifier = Modifier.fillMaxSize(),
                            isPlaying = true,
                            positionReading = reading,
                            seekGeneration = 1,
                            trackKey = "perf-test",
                        )
                    }
                }
            }
        }

        // Warmup render (shader/font atlas/halo cache)
        repeat(5) { i ->
            val ms = 3_000L + i * 16L
            pos.longValue = ms
            reading.value = PositionReading(ms, i * 16_000_000L)
            scene.render(i * 16_000_000L)
        }

        // Verify curve continuity across every 5ms step through 3.0s..10.7s (all zero-gap word boundaries + 3.35s instrumental gap).
        var prevD = builtRibbon.distanceAt(3_000.0)
        var prevPoint = builtRibbon.pointAt(prevD)
        var maxStepPx = 0f
        var maxDeltaD = 0f
        val tmpPath = Path()
        for (ms in 3_005..10_700 step 5) {
            val d = builtRibbon.distanceAt(ms.toDouble())
            val deltaD = d - prevD
            assertTrue("distance moved backwards at ${ms}ms ($prevD -> $d)", deltaD >= -1e-4f)
            if (deltaD > maxDeltaD) maxDeltaD = deltaD
            val pt = builtRibbon.pointAt(d)
            val stepPx = kotlin.math.hypot((pt.x - prevPoint.x).toDouble(), (pt.y - prevPoint.y).toDouble()).toFloat()
            if (stepPx > maxStepPx) maxStepPx = stepPx
            prevD = d
            prevPoint = pt
        }
        assertTrue("max 5ms step must remain smooth without teleports (was $maxStepPx px)", maxStepPx < 8f)
        builtRibbon.writeSegment(0f, builtRibbon.length, tmpPath)
        assertTrue("writeSegment generated empty bounds", !tmpPath.getBounds().isEmpty)

        // Profile 60 consecutive animation frames (at 1280x720).
        val frameTimesMs = DoubleArray(60)
        for (f in 0 until 60) {
            val ms = 3_080L + f * 16L
            pos.longValue = ms
            reading.value = PositionReading(ms, f * 16_000_000L)
            val t0 = System.nanoTime()
            val img = scene.render((f + 5) * 16_666_667L)
            val t1 = System.nanoTime()
            frameTimesMs[f] = (t1 - t0) / 1_000_000.0
            assertTrue(img.width == 1280 && img.height == 720)
        }
        scene.close()
        val sortedTimes = frameTimesMs.sorted()
        val avgMs = frameTimesMs.average()
        val p95Ms = sortedTimes[(sortedTimes.size * 0.95).toInt().coerceAtMost(sortedTimes.lastIndex)]
        println("PROFILE_MELODY_1280x720 avg=${"%.2f".format(avgMs)}ms p95=${"%.2f".format(p95Ms)}ms max=${"%.2f".format(sortedTimes.last())}ms max5msStepPx=${"%.2f".format(maxStepPx)}")
    }
}
