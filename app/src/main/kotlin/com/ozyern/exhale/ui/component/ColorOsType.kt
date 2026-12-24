/*
 * Copyright (C) 2026 ozyern and contributors
 * Licensed under the GNU GPL v3. See LICENSE and NOTICE.
 */

package com.ozyern.exhale.ui.component

import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ozyern.exhale.R

/**
 * OPPO Sans, the ColorOS system face, cut down to Latin. One variable file, named at each weight
 * so `FontWeight` picks the right point on its axis.
 */
val OppoSans: FontFamily = FontFamily(
    listOf(300, 400, 500, 600, 700).map { w ->
        Font(
            R.font.oppo_sans,
            weight = FontWeight(w),
            variationSettings = FontVariation.Settings(FontVariation.weight(w)),
        )
    },
)

/** Lays [content] out in OPPO Sans, every text style of the theme switched over to it. */
@Composable
fun ColorOsType(content: @Composable () -> Unit) {
    val t = MaterialTheme.typography
    fun TextStyle.oppo() = copy(fontFamily = OppoSans)
    val typography = Typography(
        displayLarge = t.displayLarge.oppo(), displayMedium = t.displayMedium.oppo(), displaySmall = t.displaySmall.oppo(),
        headlineLarge = t.headlineLarge.oppo(), headlineMedium = t.headlineMedium.oppo(), headlineSmall = t.headlineSmall.oppo(),
        titleLarge = t.titleLarge.oppo(), titleMedium = t.titleMedium.oppo(), titleSmall = t.titleSmall.oppo(),
        bodyLarge = t.bodyLarge.oppo(), bodyMedium = t.bodyMedium.oppo(), bodySmall = t.bodySmall.oppo(),
        labelLarge = t.labelLarge.oppo(), labelMedium = t.labelMedium.oppo(), labelSmall = t.labelSmall.oppo(),
    )
    MaterialTheme(colorScheme = MaterialTheme.colorScheme, shapes = MaterialTheme.shapes, typography = typography) {
        androidx.compose.material3.ProvideTextStyle(MaterialTheme.typography.bodyLarge, content)
    }
}

private val GoldLight = Color(0xFFFFE7A8)
private val Gold = Color(0xFFFFC24A)
private val GoldDeep = Color(0xFFE08A12)

/**
 * The "Exhale" wordmark, lettered the way ColorOS letters its own name: a monoline geometric face
 * with round ends, a round "Ɛ" for the capital, single-storey "a", and a gold that is pale at the
 * top of the strokes and deep at their feet, glowing warm behind them.
 *
 * No font has that Ɛ, so the six letters are drawn here as strokes on a fixed grid (units of the
 * ascender height), which also keeps them sharp at every size.
 */
@Composable
fun ExhaleGlowWordmark(
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 64.sp,
) {
    val height = (fontSize.value * 0.78f).dp
    val width = height * (WordmarkWidth / WordmarkH)
    val path = remember { sonaraPath() }
    Box(modifier.size(width, height), contentAlignment = Alignment.Center) {
        // A soft shadow under the letters, as the ColorOS mark sits on its wallpaper: it lifts
        // them off a bright background without a glow drawing attention to itself.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            androidx.compose.foundation.Canvas(
                Modifier
                    .matchParentSize()
                    .blur(height * 0.07f, BlurredEdgeTreatment.Unbounded),
            ) {
                val k = size.height / WordmarkH
                scale(k, k, pivot = Offset.Zero) {
                    translate(top = 0.035f) {
                        drawPath(path, Color.Black.copy(alpha = 0.30f), style = wordmarkStroke(StrokeW * 1.15f))
                    }
                }
            }
        }
        // The letters: white, a breath translucent so the wallpaper's colour carries into them,
        // a touch brighter at the top than at the foot.
        androidx.compose.foundation.Canvas(Modifier.matchParentSize()) {
            val k = size.height / WordmarkH
            scale(k, k, pivot = Offset.Zero) {
                drawPath(
                    path,
                    Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = 0.97f), Color.White.copy(alpha = 0.86f)),
                        startY = 0f,
                        endY = WordmarkH,
                    ),
                    style = wordmarkStroke(StrokeW),
                )
            }
        }
    }
}

private const val WordmarkH = 1.45f
private const val XTop = 0.45f
private const val StrokeW = 0.14f
private const val Gap = 0.14f
private const val CapH = 1.36f
private const val CapSquash = 0.96f

private fun wordmarkStroke(w: Float) = androidx.compose.ui.graphics.drawscope.Stroke(
    width = w,
    cap = androidx.compose.ui.graphics.StrokeCap.Round,
    join = androidx.compose.ui.graphics.StrokeJoin.Round,
)

private val WordmarkWidth: Float = run {
    val rA = (WordmarkH - XTop - StrokeW) / 2
    val advances = listOf(0.78f + StrokeW, 2 * rA + StrokeW, 2 * 0.36f + StrokeW, 2 * rA + StrokeW, 0.44f * 1.35f + StrokeW, 2 * rA + StrokeW)
    advances.sum() + Gap * (advances.size - 1)
}

/** The six letters of "Sonara" as one stroked path, on a grid where the ascender is [WordmarkH] tall. */
private fun sonaraPath(): androidx.compose.ui.graphics.Path {
    val p = androidx.compose.ui.graphics.Path()
    val w = StrokeW
    val bottom = WordmarkH - w / 2
    var x = 0f

    // S
    val sTop = WordmarkH - CapH + w / 2
    val sMid = (sTop + bottom) / 2f
    val sw = 0.78f
    val sx0 = x + w / 2
    val sx1 = sx0 + sw
    val sCx = sx0 + sw / 2f
    p.moveTo(sx1 - 0.06f, sTop + 0.16f)
    p.cubicTo(sx1 - 0.12f, sTop, sCx + 0.15f, sTop, sCx, sTop)
    p.cubicTo(sx0 + 0.12f, sTop, sx0, sTop + 0.14f, sx0, (sTop + sMid) / 2f)
    p.cubicTo(sx0, sMid - 0.06f, sx1, sMid + 0.06f, sx1, (sMid + bottom) / 2f)
    p.cubicTo(sx1, bottom - 0.14f, sx1 - 0.12f, bottom, sCx, bottom)
    p.cubicTo(sCx - 0.15f, bottom, sx0 + 0.12f, bottom, sx0 + 0.06f, bottom - 0.16f)
    x += sw + w + Gap

    // o
    val rA = (WordmarkH - XTop - w) / 2
    var cx = x + w / 2 + rA
    val cy = XTop + w / 2 + rA
    p.addOval(androidx.compose.ui.geometry.Rect(cx - rA, cy - rA, cx + rA, cy + rA))
    x += 2 * rA + w + Gap

    // n
    val rr = 0.36f
    val nx = x + w / 2
    p.moveTo(nx, XTop + w / 2); p.lineTo(nx, bottom)
    val nCy = XTop + w / 2 + rr
    p.moveTo(nx, nCy)
    p.arcTo(androidx.compose.ui.geometry.Rect(nx, nCy - rr, nx + 2 * rr, nCy + rr), 180f, 180f, false)
    p.lineTo(nx + 2 * rr, bottom)
    x += 2 * rr + w + Gap

    // a: a full bowl and its stem on the right.
    cx = x + w / 2 + rA
    p.addOval(androidx.compose.ui.geometry.Rect(cx - rA, cy - rA, cx + rA, cy + rA))
    p.moveTo(cx + rA, XTop + w / 2); p.lineTo(cx + rA, bottom)
    x += 2 * rA + w + Gap

    // r
    val rw = 0.44f
    val rx = x + w / 2
    p.moveTo(rx, XTop + w / 2); p.lineTo(rx, bottom)
    val rArchH = rw * 0.85f
    p.moveTo(rx, XTop + w / 2 + rArchH)
    p.arcTo(androidx.compose.ui.geometry.Rect(rx, XTop + w / 2, rx + 2 * rw, XTop + w / 2 + 2 * rArchH), 180f, 125f, false)
    x += rw * 1.35f + w + Gap

    // a: a full bowl and its stem on the right.
    cx = x + w / 2 + rA
    p.addOval(androidx.compose.ui.geometry.Rect(cx - rA, cy - rA, cx + rA, cy + rA))
    p.moveTo(cx + rA, XTop + w / 2); p.lineTo(cx + rA, bottom)
    return p
}

/** The version under the wordmark, in OPPO Sans: large, light, white. */
@Composable
fun ColorOsVersionText(version: String, fontSize: TextUnit = 40.sp, modifier: Modifier = Modifier) {
    Text(
        text = version,
        style = TextStyle(
            fontFamily = OppoSans,
            fontWeight = FontWeight.Normal,
            fontSize = fontSize,
            color = Color.White.copy(alpha = 0.94f),
            letterSpacing = 0.2.sp,
            // Two digits can land on the brightest part of the artwork.
            shadow = androidx.compose.ui.graphics.Shadow(Color.Black.copy(alpha = 0.85f), blurRadius = 14f),
        ),
        modifier = modifier,
    )
}
