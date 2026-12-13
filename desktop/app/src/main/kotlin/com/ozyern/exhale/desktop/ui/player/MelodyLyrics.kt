/*
 * Exhale Project Original (2026)
 * ozyern (github.com/ozyern)
 * Licensed Under GPL-3.0 | see git history for contributors
 *
 * Compose Multiplatform Desktop port of the mobile Melody lyrics renderer:
 * every word sits on a note bar at its own pitch, joined by one curving melodic
 * ribbon with a travelling point of light.
 */

package com.ozyern.exhale.desktop.ui.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.ozyern.exhale.desktop.data.LocalSettings
import com.ozyern.exhale.desktop.lyrics.DesktopLyricClock
import com.ozyern.exhale.desktop.lyrics.DesktopRomanizer
import com.ozyern.exhale.desktop.lyrics.LyricLine
import com.ozyern.exhale.desktop.lyrics.Lyrics
import com.ozyern.exhale.desktop.lyrics.PositionReading
import com.ozyern.exhale.desktop.lyrics.clockDiscontinuity
import com.ozyern.exhale.desktop.lyrics.desktopFrameNanos
import com.ozyern.exhale.desktop.lyrics.desktopLyricClockReading
import com.ozyern.exhale.desktop.player.AudioEffects
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random

@Composable
internal fun MelodyLyricsView(
    lyrics: Lyrics.Synced,
    position: State<Long>,
    isPlaying: Boolean,
    scale: Float,
    romanize: Boolean,
    romanizeAsMain: Boolean,
    onSeek: (Double) -> Unit,
    modifier: Modifier = Modifier,
    positionReading: StateFlow<PositionReading>? = null,
    offsetMs: Long = 0L,
    seekGeneration: Int = 0,
    trackKey: Any = Unit,
) {
    val settings = LocalSettings.current
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val playing by rememberUpdatedState(isPlaying)
    val sourceReading by rememberUpdatedState(positionReading)
    val latestOffset by rememberUpdatedState(offsetMs)
    val currentSeek by rememberUpdatedState(seekGeneration)
    val currentTrack by rememberUpdatedState(trackKey)
    val playbackSpeed by rememberUpdatedState(AudioEffects.effectiveSpeed(settings).toDouble())
    val accent = MaterialTheme.colorScheme.primary
    val glow = remember(settings.lyricsGlowColor, accent) {
        lyricsGlowColor(settings.lyricsGlowColor, accent)
    }
    val fontFamily = remember(settings.lyricsFont) { lyricsFontFamily(settings.lyricsFont) }
    val fontSizeSp = (settings.lyricsTextSize * 0.92f * scale).coerceIn(18f, 54f)
    val textStyle = remember(fontSizeSp, fontFamily) {
        TextStyle(
            fontFamily = fontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = fontSizeSp.sp,
            letterSpacing = (-0.01).em,
        )
    }

    val nonBlankLines = remember(lyrics.lines, romanize, romanizeAsMain) {
        lyrics.lines.filter { it.text.isNotBlank() }.map { line ->
            if (!romanize || !romanizeAsMain) line
            else {
                val rom = line.romanizedText ?: DesktopRomanizer.romanize(line.text)
                if (rom.isNullOrBlank()) line else line.copy(text = rom, words = emptyList())
            }
        }
    }
    if (nonBlankLines.isEmpty()) return

    BoxWithConstraints(modifier.fillMaxSize()) {
        val w = constraints.maxWidth.toFloat().coerceAtLeast(320f)
        val song = remember(nonBlankLines, textStyle, w, density) {
            buildRibbon(nonBlankLines, textMeasurer, textStyle, w, density)
        }
        if (song.words.isEmpty()) return@BoxWithConstraints

        val light = remember(density) { glowSprite(density) }
        val tint = remember(glow) { ColorFilter.tint(glow, BlendMode.SrcIn) }
        val trailColors = remember(glow) { listOf(Color.Transparent, glow) }
        val blurPx = with(density) { 6.dp.toPx() }
        val haloCache = remember(song, glow, blurPx, density) { WordHaloCache(glow, blurPx, density) }

        val clock = remember(trackKey) {
            DesktopLyricClock(positionReading?.value?.positionMs ?: position.value)
        }
        val displayMs = remember(trackKey) {
            mutableDoubleStateOf(((positionReading?.value?.positionMs ?: position.value) + offsetMs).toDouble())
        }
        // camera = [camX, camY, vx, vy, chaseX, chaseY, phraseVx, phraseVy]
        val camera = remember(song) {
            val initialMs = if (positionReading != null) {
                (positionReading.value.positionMs + offsetMs).toDouble()
            } else {
                position.value.toDouble()
            }
            val start = song.pointAt(song.distanceAt(initialMs))
            floatArrayOf(start.x, start.y, 0f, 0f, start.x, start.y, 0f, 0f)
        }
        val frame = remember { mutableLongStateOf(0L) }

        LaunchedEffect(song, settings.reducedMotion) {
            var lastNanos = desktopFrameNanos(withFrameNanos { it })
            var lastTargetX = Float.NaN
            var lastTargetY = Float.NaN
            while (true) {
                val frameNanos = withFrameNanos { it }
                val now = desktopFrameNanos(frameNanos)
                val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                lastNanos = now
                val readingFlow = sourceReading
                val tMs = if (readingFlow != null) {
                    val raw = readingFlow.value
                    val clkReading = desktopLyricClockReading(
                        reading = raw,
                        fallbackPositionMs = raw.positionMs,
                        discontinuity = clockDiscontinuity(currentSeek, currentTrack),
                        isPlaying = playing,
                        playbackSpeed = playbackSpeed,
                    )
                    clock.frame(now / 1_000_000.0, clkReading) + latestOffset
                } else {
                    position.value.toDouble()
                }
                if (readingFlow != null) displayMs.doubleValue = tMs
                val target = song.pointAt(song.distanceAt(tMs))
                if (settings.reducedMotion) {
                    camera[0] = target.x
                    camera[1] = target.y
                    camera[2] = 0f
                    camera[3] = 0f
                    camera[4] = target.x
                    camera[5] = target.y
                    camera[6] = 0f
                    camera[7] = 0f
                    lastTargetX = target.x
                    lastTargetY = target.y
                } else if (dt > 0f) {
                    val jumpDist = hypot(target.x - camera[0], target.y - camera[1])
                    if (jumpDist > w * 1.4f) {
                        // Far seek across screens: bring the camera cleanly near the new section without multi-second flyby.
                        camera[0] = target.x
                        camera[1] = target.y
                        camera[2] = 0f
                        camera[3] = 0f
                        camera[4] = target.x
                        camera[5] = target.y
                        camera[6] = 0f
                        camera[7] = 0f
                        lastTargetX = target.x
                        lastTargetY = target.y
                    } else {
                        if (!lastTargetX.isNaN()) {
                            val rawVx = ((target.x - lastTargetX) / dt).coerceIn(-w * 2.5f, w * 2.5f)
                            val rawVy = ((target.y - lastTargetY) / dt).coerceIn(-w * 1.5f, w * 1.5f)
                            val velAlpha = 1f - exp(-dt / PhraseVelocityTau)
                            camera[6] += (rawVx - camera[6]) * velAlpha
                            camera[7] += (rawVy - camera[7]) * velAlpha
                        }
                        lastTargetX = target.x
                        lastTargetY = target.y

                        val steps = 4
                        val h4 = dt / steps
                        val chaseAlpha = 1f - exp(-h4 / ChaseAnchorTau)
                        repeat(steps) {
                            camera[4] += (target.x - camera[4]) * chaseAlpha
                            camera[5] += (target.y - camera[5]) * chaseAlpha
                            val ax = -CameraStiffnessX * (camera[0] - camera[4]) + CameraFrictionX * (PhraseFeedforward * camera[6] - camera[2])
                            val ay = -CameraStiffnessY * (camera[1] - camera[5]) + CameraFrictionY * (PhraseFeedforwardY * camera[7] - camera[3])
                            camera[2] += ax * h4
                            camera[3] += ay * h4
                            camera[0] += camera[2] * h4
                            camera[1] += camera[3] * h4
                        }
                        // Keep the indicator inside the readable middle band on fast verses / narrow split panels.
                        val maxLead = w * 0.24f
                        val dx = target.x - camera[0]
                        if (abs(dx) > maxLead) {
                            camera[0] = target.x - maxLead * kotlin.math.sign(dx)
                        }
                    }
                }
                frame.longValue++
                if (!playing && hypot(camera[2], camera[3]) < 1f && hypot(target.x - camera[0], target.y - camera[1]) < 1f) {
                    val heldAt = position.value
                    val heldOffset = latestOffset
                    val heldSeek = currentSeek
                    if (readingFlow != null) {
                        merge(
                            snapshotFlow { playing || latestOffset != heldOffset || currentSeek != heldSeek }.filter { it }.map { },
                            readingFlow.drop(1).map { },
                        ).first()
                    } else {
                        snapshotFlow { playing || position.value != heldAt }.first { it }
                    }
                    lastNanos = desktopFrameNanos(withFrameNanos { it })
                    lastTargetX = Float.NaN
                    lastTargetY = Float.NaN
                }
            }
        }

        val window = remember { Path() }
        val litWindow = remember { Path() }

        Canvas(
            Modifier
                .fillMaxSize()
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithContent {
                    drawContent()
                    drawRect(
                        Brush.horizontalGradient(
                            0f to Color.Transparent,
                            0.10f to Color.Black,
                            0.90f to Color.Black,
                            1f to Color.Transparent,
                        ),
                        blendMode = BlendMode.DstIn,
                    )
                }
                .pointerInput(song, settings.lyricsClickToSeek) {
                    if (!settings.lyricsClickToSeek) return@pointerInput
                    detectTapGestures { tap ->
                        val focusX = size.width * 0.40f
                        val focusY = size.height * 0.50f
                        val worldX = tap.x - (focusX - camera[0])
                        val worldY = tap.y - (focusY - camera[1])
                        val hit = song.words.firstOrNull { wd ->
                            worldX in (wd.x - 12f)..(wd.x + wd.width + 12f) &&
                                abs(worldY - wd.y) <= 44.dp.toPx()
                        }
                        if (hit != null) {
                            onSeek(hit.startMs / 1000.0)
                        } else {
                            val tNow = if (sourceReading != null) displayMs.doubleValue else position.value.toDouble()
                            val current = song.lineAt(tNow)
                            val to = if (tap.x < size.width / 2f) {
                                max(0, current - 1)
                            } else {
                                min(song.lineStarts.lastIndex, current + 1)
                            }
                            onSeek(song.lineStarts[to] / 1000.0)
                        }
                    }
                },
        ) {
            frame.longValue
            val t = if (sourceReading != null) displayMs.doubleValue else position.value.toDouble()
            val d = song.distanceAt(t)
            val focus = Offset(size.width * 0.40f, size.height * 0.50f)
            val ox = focus.x - camera[0]
            val oy = focus.y - camera[1]
            val hair = 1.5.dp.toPx()
            val barStroke = 6.dp.toPx()
            val barHalo = 14.dp.toPx()
            val inset = 2.dp.toPx()
            val lift = 12.dp.toPx()
            val sweepWidth = 3.dp.toPx()

            val from = (d - w * 1.1f).coerceAtLeast(0f)
            val to = (d + w * 1.3f).coerceAtMost(song.length)
            song.writeSegment(from, to, window)
            val point = song.pointAt(d)

            translate(ox, oy) {
                // Faint upcoming ribbon
                drawPath(
                    path = window,
                    color = Color.White.copy(alpha = 0.18f),
                    style = Stroke(width = hair, cap = StrokeCap.Round),
                )

                // Lit ribbon behind the travelling point
                if (d > from) {
                    song.writeSegment(from, d, litWindow)
                    val trailBrush = Brush.horizontalGradient(
                        colors = trailColors,
                        startX = point.x - w * 0.85f,
                        endX = point.x.coerceAtLeast(point.x - w * 0.85f + 1f),
                    )
                    if (settings.lyricsGlow) {
                        drawPath(
                            path = litWindow,
                            brush = trailBrush,
                            alpha = 0.22f,
                            style = Stroke(width = 9.dp.toPx(), cap = StrokeCap.Round),
                        )
                    }
                    drawPath(
                        path = litWindow,
                        brush = trailBrush,
                        alpha = 1f,
                        style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round),
                    )
                }

                // Words and note bars along the ribbon
                for (i in song.firstFrom(from) until song.words.size) {
                    val word = song.words[i]
                    if (word.from > to) break
                    if (word.to < from) continue
                    val behind = d - word.to
                    val barStart = word.x + inset
                    val barEnd = (word.x + word.width - inset).coerceAtLeast(barStart + 1f)
                    val progress = if (word.to > word.from) ((d - word.from) / (word.to - word.from)).coerceIn(0f, 1f) else 0f
                    val splitX = barStart + (barEnd - barStart) * progress

                    if (d < word.to) {
                        drawLine(
                            color = Color.White.copy(alpha = 0.22f),
                            start = Offset(splitX, word.y),
                            end = Offset(barEnd, word.y),
                            strokeWidth = barStroke,
                            cap = StrokeCap.Round,
                        )
                    }
                    if (d > word.from) {
                        val fade = if (d >= word.to) (1f - behind / (w * 0.95f)).coerceIn(0.25f, 1f) else 1f
                        if (settings.lyricsGlow) {
                            drawLine(
                                color = glow.copy(alpha = 0.25f * fade),
                                start = Offset(barStart, word.y),
                                end = Offset(splitX, word.y),
                                strokeWidth = barHalo,
                                cap = StrokeCap.Round,
                            )
                        }
                        drawLine(
                            color = glow.copy(alpha = 0.95f * fade),
                            start = Offset(barStart, word.y),
                            end = Offset(splitX, word.y),
                            strokeWidth = barStroke,
                            cap = StrokeCap.Round,
                        )
                    }

                    val baseline = word.layout.firstBaseline
                    when {
                        d >= word.to -> {
                            val fade = (1f - behind / (w * 0.95f)).coerceIn(0.22f, 1f)
                            drawText(
                                textLayoutResult = word.layout,
                                color = Color.White.copy(alpha = 0.92f * fade),
                                topLeft = Offset(word.x, word.y - lift - baseline),
                            )
                        }
                        d <= word.from -> {
                            drawText(
                                textLayoutResult = word.layout,
                                color = Color.White.copy(alpha = 0.30f),
                                topLeft = Offset(word.x, word.y - lift - baseline),
                            )
                        }
                        else -> {
                            val since = (t - word.startMs).coerceAtLeast(0.0)
                            val up = if (settings.reducedMotion) 0f else 1f - LiftSpring.remaining(since)
                            val v = lift + 4.dp.toPx() * up
                            val topY = word.y - v - baseline
                            drawText(
                                textLayoutResult = word.layout,
                                color = Color.White.copy(alpha = 0.30f),
                                topLeft = Offset(word.x, topY),
                            )
                            val clipRight = word.x + word.width * progress + sweepWidth * (progress / 0.05f).coerceIn(0f, 1f)
                            clipRect(
                                left = word.x - 16.dp.toPx(),
                                top = topY - 16.dp.toPx(),
                                right = clipRight,
                                bottom = word.y + 16.dp.toPx(),
                            ) {
                                if (settings.lyricsGlow) {
                                    val (haloImg, pad) = haloCache.get(word)
                                    drawImage(haloImg, topLeft = Offset(word.x - pad, topY - pad))
                                } else {
                                    drawText(
                                        textLayoutResult = word.layout,
                                        color = Color.White,
                                        topLeft = Offset(word.x, topY),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Travelling point of light
            val at = Offset(point.x + ox, point.y + oy)
            stamp(light, at, 46.dp.toPx(), if (settings.lyricsGlow) 0.8f else 0.35f, tint)
            drawCircle(Color.White, radius = 3.dp.toPx(), center = at)
        }
    }
}

private const val CameraStiffnessX = 12f
private val CameraFrictionX = 2f * sqrt(CameraStiffnessX)
private const val CameraStiffnessY = 9f
private val CameraFrictionY = 2f * sqrt(CameraStiffnessY)
private const val ChaseAnchorTau = 0.085f
private const val PhraseVelocityTau = 0.42f
private const val PhraseFeedforward = 0.65f
private const val PhraseFeedforwardY = 0.40f
private const val MinPhraseGlideMs = 220.0
private const val MinKnotDtMs = 1.0

private class WordHaloCache(
    private val glowColor: Color,
    private val blurPx: Float,
    private val density: Density,
) {
    private val map = LinkedHashMap<MelodyWord, Pair<ImageBitmap, Int>>(8, 0.75f, true)

    fun get(word: MelodyWord): Pair<ImageBitmap, Int> {
        map[word]?.let { return it }
        val pad = (blurPx * 2f).roundToInt().coerceAtLeast(8)
        val wPx = (word.layout.size.width + pad * 2).coerceIn(1, 2048)
        val hPx = (word.layout.size.height + pad * 2).coerceIn(1, 1024)
        val image = ImageBitmap(wPx, hPx)
        CanvasDrawScope().draw(density, LayoutDirection.Ltr, ComposeCanvas(image), Size(wPx.toFloat(), hPx.toFloat())) {
            drawText(
                textLayoutResult = word.layout,
                color = Color.White,
                topLeft = Offset(pad.toFloat(), pad.toFloat()),
                shadow = Shadow(glowColor.copy(alpha = 0.85f), Offset.Zero, blurPx),
            )
        }
        if (map.size >= 6) {
            val eldest = map.entries.firstOrNull()?.key
            if (eldest != null) map.remove(eldest)
        }
        return (image to pad).also { map[word] = it }
    }
}

private object LiftSpring {
    private const val OMEGA = (2.0 * PI / 0.18).toFloat()
    fun remaining(ms: Double): Float {
        val t = (ms / 1000.0).toFloat()
        return (1f + OMEGA * t) * exp(-OMEGA * t)
    }
}

internal class MelodyWord(
    val layout: TextLayoutResult,
    val x: Float,
    val y: Float,
    val width: Float,
    val from: Float,
    val to: Float,
    val startMs: Long,
    val endMs: Long,
)

/**
 * One S-cubic connector between `(x0, y0)` and `(x1, y1)` along curve distances `[from .. to]`,
 * with a precomputed uniform-arc lookup table for O(1) point sampling and sub-segment slicing.
 */
internal class RibbonConnector(
    val x0: Float,
    val y0: Float,
    val x1: Float,
    val y1: Float,
    val from: Float,
    val to: Float,
) {
    val midX: Float = (x0 + x1) * 0.5f
    private val lutU = FloatArray(LUT_COUNT)
    private val lutX = FloatArray(LUT_COUNT)
    private val lutY = FloatArray(LUT_COUNT)

    init {
        val samples = 32
        val rawX = FloatArray(samples + 1)
        val rawY = FloatArray(samples + 1)
        val cumLen = FloatArray(samples + 1)
        for (j in 0..samples) {
            val u = j / samples.toFloat()
            val px = evalCubic(x0, midX, midX, x1, u)
            val py = evalCubic(y0, y0, y1, y1, u)
            rawX[j] = px
            rawY[j] = py
            if (j > 0) {
                cumLen[j] = cumLen[j - 1] + hypot(px - rawX[j - 1], py - rawY[j - 1])
            }
        }
        val total = cumLen[samples].coerceAtLeast(1e-4f)
        var cursor = 0
        for (k in 0 until LUT_COUNT) {
            val target = total * (k / (LUT_COUNT - 1f))
            while (cursor < samples - 1 && cumLen[cursor + 1] < target) cursor++
            val seg = (cumLen[cursor + 1] - cumLen[cursor]).coerceAtLeast(1e-5f)
            val alpha = ((target - cumLen[cursor]) / seg).coerceIn(0f, 1f)
            val u = (cursor + alpha) / samples.toFloat()
            lutU[k] = u
            lutX[k] = evalCubic(x0, midX, midX, x1, u)
            lutY[k] = evalCubic(y0, y0, y1, y1, u)
        }
    }

    fun pointAt(distance: Float): Offset {
        val span = (to - from).coerceAtLeast(1e-4f)
        val frac = ((distance - from) / span).coerceIn(0f, 1f) * (LUT_COUNT - 1)
        val idx = frac.toInt().coerceIn(0, LUT_COUNT - 2)
        val f = frac - idx
        return Offset(
            lutX[idx] + (lutX[idx + 1] - lutX[idx]) * f,
            lutY[idx] + (lutY[idx + 1] - lutY[idx]) * f,
        )
    }

    private fun uAt(distance: Float): Float {
        val span = (to - from).coerceAtLeast(1e-4f)
        val frac = ((distance - from) / span).coerceIn(0f, 1f) * (LUT_COUNT - 1)
        val idx = frac.toInt().coerceIn(0, LUT_COUNT - 2)
        val f = frac - idx
        return (lutU[idx] + (lutU[idx + 1] - lutU[idx]) * f).coerceIn(0f, 1f)
    }

    fun appendSlice(fromD: Float, toD: Float, dst: Path, moveStart: Boolean) {
        val u0 = if (fromD <= from + 0.01f) 0f else uAt(fromD)
        val u1 = if (toD >= to - 0.01f) 1f else uAt(toD)
        if (u1 <= u0) return
        if (u0 == 0f && u1 == 1f) {
            if (moveStart) dst.moveTo(x0, y0)
            dst.cubicTo(midX, y0, midX, y1, x1, y1)
            return
        }
        // Subdivide [0..1] to [u0..u1] via de Casteljau blossom in 1D per axis.
        val sx = sliceCubic(x0, midX, midX, x1, u0, u1)
        val sy = sliceCubic(y0, y0, y1, y1, u0, u1)
        if (moveStart) dst.moveTo(sx[0], sy[0])
        dst.cubicTo(sx[1], sy[1], sx[2], sy[2], sx[3], sy[3])
    }

    private companion object {
        const val LUT_COUNT = 17

        fun evalCubic(p0: Float, p1: Float, p2: Float, p3: Float, u: Float): Float {
            val inv = 1f - u
            return inv * inv * inv * p0 +
                3f * inv * inv * u * p1 +
                3f * inv * u * u * p2 +
                u * u * u * p3
        }

        fun lerp(a: Float, b: Float, u: Float): Float = a + (b - a) * u

        fun sliceCubic(p0: Float, p1: Float, p2: Float, p3: Float, u0: Float, u1: Float): FloatArray {
            // Right sub-arc [u0..1]
            val q0 = lerp(p0, p1, u0); val q1 = lerp(p1, p2, u0); val q2 = lerp(p2, p3, u0)
            val r0 = lerp(q0, q1, u0); val r1 = lerp(q1, q2, u0)
            val a0 = lerp(r0, r1, u0)
            // Normalize u1 inside [u0..1]
            val v = if (u0 >= 1f - 1e-5f) 1f else ((u1 - u0) / (1f - u0)).coerceIn(0f, 1f)
            val s0 = lerp(a0, r1, v); val s1 = lerp(r1, q2, v); val s2 = lerp(q2, p3, v)
            val t0 = lerp(s0, s1, v); val t1 = lerp(s1, s2, v)
            val b3 = lerp(t0, t1, v)
            return floatArrayOf(a0, s0, t0, b3)
        }
    }
}

/**
 * Monotonic C1-continuous Fritsch-Carlson cubic Hermite time -> arc-distance mapping.
 * Ensures smooth velocity across word-to-word transitions without teleports or restarts.
 */
internal class PchipDistanceCurve(
    private val times: DoubleArray,
    private val dists: DoubleArray,
) {
    private val count = times.size
    private val slopes = DoubleArray(count)

    init {
        if (count >= 2) {
            val secants = DoubleArray(count - 1)
            val dts = DoubleArray(count - 1)
            for (k in 0 until count - 1) {
                val dt = (times[k + 1] - times[k]).coerceAtLeast(1e-3)
                dts[k] = dt
                secants[k] = ((dists[k + 1] - dists[k]) / dt).coerceAtLeast(0.0)
            }
            slopes[0] = secants[0]
            slopes[count - 1] = secants[count - 2]
            for (k in 1 until count - 1) {
                val sPrev = secants[k - 1]
                val sNext = secants[k]
                if (sPrev <= 0.0 || sNext <= 0.0) {
                    slopes[k] = 0.0
                } else {
                    val w1 = 2.0 * dts[k] + dts[k - 1]
                    val w2 = dts[k] + 2.0 * dts[k - 1]
                    val raw = (w1 + w2) / (w1 / sPrev + w2 / sNext)
                    slopes[k] = raw.coerceAtMost(min(sPrev, sNext) * 2.5)
                }
            }
        }
    }

    fun evaluate(t: Double): Float {
        if (count == 0) return 0f
        if (t <= times[0]) return dists[0].toFloat()
        if (t >= times[count - 1]) return dists[count - 1].toFloat()
        var lo = 0
        var hi = count - 2
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (times[mid] <= t) lo = mid + 1 else hi = mid - 1
        }
        val i = hi.coerceIn(0, count - 2)
        val dt = (times[i + 1] - times[i]).coerceAtLeast(1e-3)
        val s = ((t - times[i]) / dt).coerceIn(0.0, 1.0)
        val s2 = s * s
        val s3 = s2 * s
        val h00 = 2.0 * s3 - 3.0 * s2 + 1.0
        val h10 = s3 - 2.0 * s2 + s
        val h01 = -2.0 * s3 + 3.0 * s2
        val h11 = s3 - s2
        val d = h00 * dists[i] + h10 * dt * slopes[i] + h01 * dists[i + 1] + h11 * dt * slopes[i + 1]
        return d.coerceIn(dists[i], dists[i + 1]).toFloat()
    }
}

internal class MelodyRibbon(
    val words: List<MelodyWord>,
    private val connectors: List<RibbonConnector>,
    val lineStarts: List<Long>,
    val length: Float,
    private val curve: PchipDistanceCurve,
) {
    fun pointAt(distance: Float): Offset {
        val d = distance.coerceIn(0f, length)
        val idx = firstFrom(d)
        if (idx < words.size) {
            val w = words[idx]
            if (d >= w.from) {
                return Offset(w.x + (d - w.from).coerceIn(0f, w.width), w.y)
            }
            val connIdx = idx - 1
            if (connIdx in connectors.indices) {
                return connectors[connIdx].pointAt(d)
            }
        }
        val tail = connectors.lastOrNull()
        if (tail != null && d >= tail.from) return tail.pointAt(d)
        val last = words.last()
        return Offset(last.x + last.width, last.y)
    }

    fun distanceAt(t: Double): Float = curve.evaluate(t)

    fun writeSegment(fromD: Float, toD: Float, dst: Path) {
        dst.reset()
        val a = fromD.coerceIn(0f, length)
        val b = toD.coerceIn(0f, length)
        if (b <= a || words.isEmpty()) return
        var started = false
        var i = firstFrom(a)
        // If `a` sits inside connector i-1 (before word i), emit connector i-1 first.
        if (i in words.indices && a < words[i].from && i - 1 in connectors.indices) {
            val conn = connectors[i - 1]
            if (conn.from < b && conn.to > a) {
                conn.appendSlice(max(a, conn.from), min(b, conn.to), dst, moveStart = true)
                started = true
            }
        } else if (i >= words.size && connectors.lastOrNull()?.let { a < it.to && b > it.from } == true) {
            val conn = connectors.last()
            conn.appendSlice(max(a, conn.from), min(b, conn.to), dst, moveStart = true)
            return
        }

        while (i < words.size) {
            val w = words[i]
            if (w.from >= b) break
            if (w.to > a) {
                val xA = w.x + (max(a, w.from) - w.from).coerceIn(0f, w.width)
                val xB = w.x + (min(b, w.to) - w.from).coerceIn(0f, w.width)
                if (!started) {
                    dst.moveTo(xA, w.y)
                    started = true
                }
                if (xB > xA) dst.lineTo(xB, w.y)
            }
            val conn = connectors.getOrNull(i)
            if (conn != null && conn.from < b && conn.to > a) {
                conn.appendSlice(max(a, conn.from), min(b, conn.to), dst, moveStart = !started)
                started = true
            }
            i++
        }
    }

    fun lineAt(t: Double): Int {
        var i = lineStarts.size - 1
        while (i > 0 && lineStarts[i] > t) i--
        return i
    }

    fun firstFrom(distance: Float): Int {
        var lo = 0
        var hi = words.size - 1
        var found = words.size
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (words[mid].to >= distance) {
                found = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        return found
    }
}

internal fun buildRibbon(
    lines: List<LyricLine>,
    measurer: TextMeasurer,
    style: TextStyle,
    width: Float,
    density: Density,
): MelodyRibbon {
    val space = measurer.measure(" ", style).size.width.toFloat()
    val breath = with(density) { 64.dp.toPx() }
    val pitchStep = with(density) { 15.dp.toPx() }
    val glideRoom = with(density) { 10.dp.toPx() }
    val words = ArrayList<MelodyWord>()
    val connectors = ArrayList<RibbonConnector>()
    val lineStarts = ArrayList<Long>()
    val piece = Path()
    val pieceMeasure = PathMeasure()
    var x = 0f
    var arc = 0f
    var pitch = 0
    var y = 0f

    fun glide(toX: Float, toY: Float, recordConnector: Boolean) {
        val mid = (x + toX) / 2f
        piece.reset()
        piece.moveTo(x, y)
        piece.cubicTo(mid, y, mid, toY, toX, toY)
        pieceMeasure.setPath(piece, false)
        val segLen = pieceMeasure.length
        if (recordConnector) {
            connectors += RibbonConnector(x, y, toX, toY, arc, arc + segLen)
        }
        arc += segLen
        x = toX
        y = toY
    }

    lines.forEachIndexed { i, line ->
        val nextMs = lines.getOrNull(i + 1)?.timeMs
        val timed: List<Triple<String, Long, Long>> = if (line.words.isNotEmpty()) {
            line.words.filter { it.text.isNotBlank() }.map { Triple(it.text.trim(), it.startMs, it.endMs) }
        } else {
            val tokens = line.text.split(' ').filter { it.isNotBlank() }
            val end = nextMs?.takeIf { it > line.timeMs } ?: (line.timeMs + 4_000L)
            val span = (end - line.timeMs) / tokens.size.coerceAtLeast(1)
            tokens.mapIndexed { j, token -> Triple(token, line.timeMs + span * j, line.timeMs + span * (j + 1)) }
        }
        if (timed.isEmpty()) return@forEachIndexed
        val rnd = Random(i * 7919 + 17 + line.text.hashCode())
        lineStarts += min(line.timeMs, timed.first().second)

        timed.forEachIndexed { j, (text, start, rawEnd) ->
            val nextStart = timed.getOrNull(j + 1)?.second ?: nextMs
            var end = if (rawEnd > start) rawEnd else start + 300L
            if (nextStart != null && nextStart > start) end = min(end, nextStart)

            val before = pitch
            pitch = if (j == 0) {
                if (words.isEmpty()) 0 else (pitch + rnd.nextInt(-2, 3)).coerceIn(-2, 2)
            } else {
                val move = when (rnd.nextInt(10)) {
                    0 -> 3
                    1 -> -3
                    2, 3 -> 2
                    4, 5 -> -2
                    6, 7 -> 1
                    else -> -1
                }
                (pitch + move).let { if (it < -3 || it > 3) pitch - move else it }.coerceIn(-3, 3)
            }
            val noteY = -pitch * pitchStep
            if (words.isEmpty()) {
                y = noteY
            } else {
                val room = if (j == 0) breath else space + glideRoom + abs(pitch - before) * pitchStep * 0.55f
                glide(x + room, noteY, recordConnector = true)
            }
            val layout = measurer.measure(text, style)
            val wide = layout.size.width.toFloat().coerceAtLeast(1f)
            words += MelodyWord(layout, x, y, wide, arc, arc + wide, start, max(end, start + 1))
            x += wide
            arc += wide
        }
    }
    if (words.isNotEmpty()) glide(x + width, y, recordConnector = true)
    val ordered = words.withIndex().all { (k, wd) -> k == 0 || words[k - 1].startMs <= wd.startMs }
    val sorted = if (ordered) words else words.sortedBy { it.startMs }
    val curve = buildDistanceCurve(sorted)
    return MelodyRibbon(sorted, connectors, lineStarts, arc, curve)
}

private fun buildDistanceCurve(sorted: List<MelodyWord>): PchipDistanceCurve {
    if (sorted.isEmpty()) return PchipDistanceCurve(DoubleArray(0), DoubleArray(0))
    val knotT = ArrayList<Double>(sorted.size * 2)
    val knotD = ArrayList<Double>(sorted.size * 2)
    var lastT = Double.NEGATIVE_INFINITY
    var lastD = -1.0

    fun emit(t: Double, d: Double) {
        val safeD = maxOf(d, lastD)
        if (knotT.isEmpty()) {
            knotT += t
            knotD += safeD
            lastT = t
            lastD = safeD
        } else {
            val safeT = maxOf(t, lastT + MinKnotDtMs)
            knotT += safeT
            knotD += safeD
            lastT = safeT
            lastD = safeD
        }
    }

    for (i in sorted.indices) {
        val w = sorted[i]
        val next = sorted.getOrNull(i + 1)
        val startT = if (i == 0) w.startMs.toDouble() else maxOf(w.startMs.toDouble(), lastT + MinKnotDtMs)
        val endT = if (next == null) {
            maxOf(w.endMs.toDouble(), startT + MinKnotDtMs)
        } else {
            val nextStartT = maxOf(next.startMs.toDouble(), startT + 2.0 * MinKnotDtMs)
            val rawEndT = w.endMs.toDouble().coerceIn(startT + MinKnotDtMs, nextStartT)
            val slotMs = nextStartT - startT
            val rawGapMs = nextStartT - rawEndT
            val wordDist = (w.to - w.from).coerceAtLeast(1f)
            val gapDist = (next.from - w.to).coerceAtLeast(0f)
            if (rawGapMs < MinPhraseGlideMs && gapDist > 0.5f) {
                val prop = slotMs * (gapDist / (wordDist + gapDist))
                val minGlide = minOf(slotMs * 0.24, 110.0)
                val maxGlide = minOf(slotMs * 0.52, 260.0)
                val glideMs = prop.coerceIn(minGlide, maxOf(minGlide, maxGlide)).coerceAtLeast(rawGapMs)
                (nextStartT - glideMs).coerceAtLeast(startT + MinKnotDtMs)
            } else {
                rawEndT
            }
        }
        emit(startT, w.from.toDouble())
        emit(endT, w.to.toDouble())
    }
    return PchipDistanceCurve(knotT.toDoubleArray(), knotD.toDoubleArray())
}

private fun glowSprite(density: Density): ImageBitmap {
    val px = 128
    val image = ImageBitmap(px, px)
    CanvasDrawScope().draw(density, LayoutDirection.Ltr, ComposeCanvas(image), Size(px.toFloat(), px.toFloat())) {
        drawCircle(
            Brush.radialGradient(
                0f to Color.White,
                0.3f to Color.White.copy(alpha = 0.4f),
                1f to Color.Transparent,
                center = center,
                radius = size.minDimension / 2f,
            ),
            radius = size.minDimension / 2f,
        )
    }
    return image
}

private fun DrawScope.stamp(image: ImageBitmap, at: Offset, extent: Float, alpha: Float, tint: ColorFilter?) {
    if (alpha <= 0.004f || extent <= 0.5f) return
    val s = extent / image.width
    withTransform({
        translate(at.x - extent / 2f, at.y - extent / 2f)
        scale(s, s, pivot = Offset.Zero)
    }) {
        drawImage(image, alpha = alpha.coerceAtMost(1f), colorFilter = tint, blendMode = BlendMode.Plus)
    }
}

internal fun lyricsGlowColor(id: String, accent: Color): Color = when (id) {
    "ACCENT" -> accent
    "WHITE" -> Color.White
    "ROSE" -> Color(0xFFFF7AA2)
    "GOLD" -> Color(0xFFFFD166)
    "MINT" -> Color(0xFF6EE7B7)
    "LAVENDER" -> Color(0xFFC4B5FD)
    else -> Color(0xFF8FD8FF)
}

internal fun lyricsFontFamily(id: String): FontFamily = when (id) {
    "ROUNDED" -> FontFamily.SansSerif
    "SERIF" -> FontFamily.Serif
    "MONOSPACE" -> FontFamily.Monospace
    else -> FontFamily.Default
}
