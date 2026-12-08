package com.ozyern.exhale.tv

import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ozyern.exhale.BuildConfig
import com.ozyern.exhale.constants.LowEndTvPreference
import com.ozyern.exhale.constants.TvModePreference
import com.ozyern.exhale.playback.PlayerConnection
import com.ozyern.exhale.ui.ios.compat.AppTheme

/** True when Sonara is running in TV mode (Android TV hardware, dedicated TV build, or user override). */
val LocalTvMode = staticCompositionLocalOf { false }

/** True when running with low-end TV optimizations active (disables live glass, shaders, and heavy motion). */
val LocalLowEndTvMode = staticCompositionLocalOf { false }

/**
 * Lightweight process-wide mirror of TV runtime flags for non-Composable code paths
 * (navigation transitions, image loader sizing, and intro selection).
 */
object TvRuntimeConfig {
    @Volatile var tvActive: Boolean = BuildConfig.IS_TV_BUILD
    @Volatile var lowEndTvActive: Boolean = BuildConfig.IS_TV_BUILD
}

/**
 * Detects whether [context] is an Android TV / Google TV / Leanback device or the dedicated TV build.
 */
fun isTelevisionHardware(context: Context): Boolean {
    if (BuildConfig.IS_TV_BUILD) return true
    val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
    if (uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) return true
    val pm = context.packageManager
    @Suppress("DEPRECATION")
    return pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
        pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
}

/**
 * Detects low-RAM or older-GPU hardware common on budget Android TV sticks/boxes (1-2 GB RAM or < API 31).
 */
fun isLowEndTvHardware(context: Context): Boolean {
    if (BuildConfig.IS_TV_BUILD) return true
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    if (am != null) {
        if (am.isLowRamDevice) return true
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        // Treat <= 3 GB total RAM as low-end for heavy multi-pass RenderEffect glass & live shaders.
        if (info.totalMem > 0L && info.totalMem <= 3L * 1024L * 1024L * 1024L) return true
    }
    return Build.VERSION.SDK_INT < Build.VERSION_CODES.S
}

fun resolveTvMode(pref: TvModePreference, hardwareTv: Boolean): Boolean = when (pref) {
    TvModePreference.ON -> true
    TvModePreference.OFF -> false
    TvModePreference.AUTO -> hardwareTv
}

fun resolveLowEndTvMode(
    pref: LowEndTvPreference,
    tvActive: Boolean,
    hardwareLowEnd: Boolean,
): Boolean = when (pref) {
    LowEndTvPreference.ON -> true
    LowEndTvPreference.OFF -> false
    LowEndTvPreference.AUTO -> tvActive && hardwareLowEnd
}

@Composable
fun rememberIsTelevisionHardware(context: Context): Boolean =
    remember(context) { isTelevisionHardware(context) }

@Composable
fun rememberIsLowEndTvHardware(context: Context): Boolean =
    remember(context) { isLowEndTvHardware(context) }

/**
 * Draws a high-contrast focus ring and subtle fill when focused in TV mode.
 * No-ops completely when [LocalTvMode] is false so phone/tablet rendering is untouched.
 */
fun Modifier.tvFocusHighlight(
    shape: Shape = RoundedCornerShape(12.dp),
    borderWidth: Dp = 2.5.dp,
    scaleOnFocus: Float = 1.02f,
): Modifier = composed {
    if (!LocalTvMode.current) return@composed this
    val lowEnd = LocalLowEndTvMode.current
    var focused by remember { mutableStateOf(false) }
    val focusRingColor = AppTheme.colorScheme.primary
    val focusFill = Color.White.copy(alpha = 0.12f)
    this
        .onFocusChanged { focused = it.hasFocus }
        .then(
            if (focused && !lowEnd && scaleOnFocus != 1f) {
                Modifier.graphicsLayer {
                    scaleX = scaleOnFocus
                    scaleY = scaleOnFocus
                }
            } else {
                Modifier
            }
        )
        .then(
            if (focused) {
                Modifier
                    .background(focusFill, shape)
                    .border(borderWidth, focusRingColor, shape)
            } else {
                Modifier
            }
        )
}

/**
 * Handles TV remote hardware media/search/menu keys at the root of the app so playback
 * and core navigation work cleanly without touching the screen.
 */
fun handleTvGlobalKeyEvent(
    event: KeyEvent,
    tvActive: Boolean,
    playerConnection: PlayerConnection?,
    onTogglePlayer: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
): Boolean {
    if (!tvActive || event.type != KeyEventType.KeyDown) return false
    val keyCode = event.nativeKeyEvent.keyCode
    return when (keyCode) {
        AndroidKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
            playerConnection?.togglePlayPause()
            true
        }
        AndroidKeyEvent.KEYCODE_MEDIA_PLAY -> {
            playerConnection?.player?.let { if (!it.isPlaying) it.play() }
            true
        }
        AndroidKeyEvent.KEYCODE_MEDIA_PAUSE -> {
            playerConnection?.player?.let { if (it.isPlaying) it.pause() }
            true
        }
        AndroidKeyEvent.KEYCODE_MEDIA_STOP -> {
            playerConnection?.player?.pause()
            true
        }
        AndroidKeyEvent.KEYCODE_MEDIA_NEXT -> {
            playerConnection?.requestSkip(forward = true)
            true
        }
        AndroidKeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
            playerConnection?.requestSkip(forward = false)
            true
        }
        AndroidKeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
            playerConnection?.player?.let { p ->
                val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
                p.seekTo((p.currentPosition + 10_000L).coerceAtMost(dur))
            }
            true
        }
        AndroidKeyEvent.KEYCODE_MEDIA_REWIND -> {
            playerConnection?.player?.let { p ->
                p.seekTo((p.currentPosition - 10_000L).coerceAtLeast(0L))
            }
            true
        }
        AndroidKeyEvent.KEYCODE_SEARCH -> {
            onOpenSearch()
            true
        }
        AndroidKeyEvent.KEYCODE_INFO -> {
            onTogglePlayer()
            true
        }
        AndroidKeyEvent.KEYCODE_MENU -> {
            onOpenSettings()
            true
        }
        else -> false
    }
}
