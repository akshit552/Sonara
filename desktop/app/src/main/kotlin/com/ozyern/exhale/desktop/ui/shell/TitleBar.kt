/*
 * Copyright (C) 2026 ozyern and contributors
 * Licensed under the GNU GPL v3. See LICENSE and NOTICE.
 */

package com.ozyern.exhale.desktop.ui.shell

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import java.awt.Cursor
import java.awt.Frame
import java.awt.MouseInfo

/** Height of Exhale's own title bar. Pages start below it; their backgrounds run under it. */
val TitleBarHeight = 40.dp

/** How far content has to stay clear of the title bar — 0 where there isn't one. */
val LocalTitleBarHeight = compositionLocalOf { 0.dp }

/** What the title bar's back button does right now: close the player, or go back a page. Null hides it. */
object ChromeNav {
    var back by mutableStateOf<(() -> Unit)?>(null)

    /** Shows and hides the sidebar, from the button at its top right. Null where there's no sidebar. */
    var sidebarToggle by mutableStateOf<(() -> Unit)?>(null)

    /** Where the sidebar's pane ends, so the back button sits beside it rather than on it. */
    var sidebarEnd by mutableStateOf(0.dp)

    /** A light page under the caption (first-run setup in light mode): dark glyphs, no shade. */
    var lightCaption by mutableStateOf(false)

    /** Nothing but the immersive stage on screen: the caption fades until the pointer comes up to it. */
    var quiet by mutableStateOf(false)
}

/**
 * The window's frame. On the JetBrains Runtime the native title bar is replaced by a custom one of
 * our height with the system caption buttons hidden — Windows still handles dragging, Aero Snap,
 * double-click to maximise and edge resizing. On any other JDK the window is undecorated instead.
 */
object WindowChrome {
    private val jbrClass: Class<*>? by lazy { runCatching { Class.forName("com.jetbrains.JBR") }.getOrNull() }

    // Use reflection against JBR's built-in com.jetbrains.JBR so there is no jbr-api jar sealing conflict.
    val nativeSupported: Boolean by lazy {
        runCatching {
            jbrClass?.getMethod("isWindowDecorationsSupported")?.invoke(null) as? Boolean ?: false
        }.getOrDefault(false)
    }

    class CustomTitleBarHandle(
        private val instance: Any,
        private val forceHitTestMethod: java.lang.reflect.Method,
    ) {
        fun forceHitTest(client: Boolean) {
            runCatching { forceHitTestMethod.invoke(instance, client) }
        }
    }

    /**
     * Minimise, maximise or restore [frame] the way Windows' own caption buttons do: by posting the
     * window its system command. Setting the state directly (AWT's setExtendedState, which Compose's
     * WindowState uses) changes the window with no animation; the system command plays Windows' own
     * minimise and maximise animations. False if it couldn't be sent, so the caller falls back.
     */
    fun sysCommand(frame: Frame, command: Int): Boolean = runCatching {
        val hwnd = com.sun.jna.Native.getComponentID(frame)
        if (hwnd == 0L) return false
        User32.lib?.PostMessageW(com.sun.jna.Pointer(hwnd), WmSysCommand, com.sun.jna.Pointer(command.toLong()), com.sun.jna.Pointer.NULL) == true
    }.getOrDefault(false)

    const val ScMinimize = 0xF020
    const val ScMaximize = 0xF030
    const val ScRestore = 0xF120
    private const val WmSysCommand = 0x0112

    private const val GwlStyle = -16
    private const val GwlpWndProc = -4
    private const val WsPopup = 0x80000000L
    private const val WsCaption = 0x00C00000L
    private const val WsSysMenu = 0x00080000L
    private const val WsThickFrame = 0x00040000L
    private const val WsMinimizeBox = 0x00020000L
    private const val WsMaximizeBox = 0x00010000L
    private const val SwpNoMove = 0x0002
    private const val SwpNoSize = 0x0001
    private const val SwpNoZOrder = 0x0004
    private const val SwpFrameChanged = 0x0020
    private const val WmNcCalcSize = 0x0083
    private const val WmNcHitTest = 0x0084
    private const val WmNcMouseMove = 0x00A0
    private const val WmNcLButtonDown = 0x00A1
    private const val WmNcLButtonUp = 0x00A2
    private const val WmNcMouseLeave = 0x02A2
    private const val WmMouseMove = 0x0200
    private const val HtClient = 1
    private const val HtMinButton = 8
    private const val HtMaxButton = 9
    private const val HtClose = 20
    private const val HtLeft = 10
    private const val HtRight = 11
    private const val HtTop = 12
    private const val HtTopLeft = 13
    private const val HtTopRight = 14
    private const val HtBottom = 15
    private const val HtBottomLeft = 16
    private const val HtBottomRight = 17
    private const val SmCxSizeFrame = 32
    private const val SmCxPaddedBorder = 92
    private const val DwmwaWindowCornerPreference = 33
    private const val DwmwaBorderColor = 34
    private const val DwmwcpRound = 2

    private val wndProcs = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Frame, Any>())
    private val captionScales = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Frame, Float>())
    private val closeCallbacks = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Frame, () -> Unit>())
    internal var ncHoverHit by mutableStateOf(0)

    fun updateCaptionScale(frame: Frame, uiScale: Float) {
        captionScales[frame] = uiScale
    }

    fun registerCloseCallback(frame: Frame, onClose: () -> Unit) {
        closeCallbacks[frame] = onClose
    }

    /**
     * Installs a `WM_NCHITTEST` / `WM_NCLBUTTONUP` hook on top of JBR's `CustomTitleBar` so the
     * top-right Minimize (`HTMINBUTTON`), Maximize (`HTMAXBUTTON` -> Windows 11 Snap Layouts), and
     * Close (`HTCLOSE`) buttons always hit-test and trigger reliably instead of falling through to
     * `HTCAPTION`.
     */
    fun enableJbrCaptionButtons(frame: Frame) {
        if (!System.getProperty("os.name", "").contains("Windows", ignoreCase = true)) return
        runCatching {
            val hwndLong = com.sun.jna.Native.getComponentID(frame)
            if (hwndLong == 0L) return
            val hwnd = com.sun.jna.Pointer(hwndLong)
            val lib = User32.lib ?: return
            if (wndProcs.containsKey(frame)) return
            val prevProc = lib.GetWindowLongPtrW(hwnd, GwlpWndProc)
            val proc = object : User32.WndProc {
                override fun callback(
                    hWnd: com.sun.jna.Pointer,
                    uMsg: Int,
                    wParam: com.sun.jna.Pointer?,
                    lParam: com.sun.jna.Pointer?,
                ): com.sun.jna.Pointer {
                    when (uMsg) {
                        WmNcHitTest -> {
                            val base = lib.CallWindowProcW(com.sun.jna.Pointer(prevProc), hWnd, uMsg, wParam, lParam)
                            if (lParam != null) {
                                val packed = com.sun.jna.Pointer.nativeValue(lParam).toInt()
                                val sx = (packed and 0xFFFF).toShort().toInt()
                                val sy = ((packed shr 16) and 0xFFFF).toShort().toInt()
                                val rect = User32.Rect()
                                if (lib.GetWindowRect(hWnd, rect)) {
                                    val zoomed = lib.IsZoomed(hWnd)
                                    val dpi = runCatching { lib.GetDpiForWindow(hWnd) / 96f }.getOrElse { 1f }.coerceAtLeast(1f)
                                    val uiScale = captionScales[frame] ?: 1f
                                    val pad = if (zoomed) lib.GetSystemMetrics(SmCxSizeFrame) + lib.GetSystemMetrics(SmCxPaddedBorder) else 0
                                    val left = rect.left + pad
                                    val top = rect.top + pad
                                    val right = rect.right - pad
                                    val barH = (TitleBarHeight.value * dpi * uiScale).toInt().coerceAtLeast(24)
                                    val btnW = (46f * dpi * uiScale).toInt().coerceAtLeast(28)
                                    if (sy in top until (top + barH)) {
                                        val hit = when {
                                            sx in (right - btnW) until right -> HtClose
                                            sx in (right - 2 * btnW) until (right - btnW) -> HtMaxButton
                                            sx in (right - 3 * btnW) until (right - 2 * btnW) -> HtMinButton
                                            // Keep left-side sidebar/back buttons clickable as client area.
                                            ChromeNav.sidebarToggle != null && sx in left until (left + (300f * dpi * uiScale).toInt()) -> HtClient
                                            ChromeNav.back != null && sx in left until (left + (80f * dpi * uiScale).toInt()) -> HtClient
                                            else -> 0
                                        }
                                        if (hit != 0) {
                                            val hover = if (hit == HtMinButton || hit == HtMaxButton || hit == HtClose) hit else 0
                                            if (ncHoverHit != hover) ncHoverHit = hover
                                            return com.sun.jna.Pointer(hit.toLong())
                                        }
                                    }
                                }
                            }
                            if (ncHoverHit != 0) ncHoverHit = 0
                            return base
                        }
                        WmNcMouseMove -> {
                            val hit = wParam?.let { com.sun.jna.Pointer.nativeValue(it).toInt() } ?: 0
                            val wanted = if (hit == HtMinButton || hit == HtMaxButton || hit == HtClose) hit else 0
                            if (ncHoverHit != wanted) ncHoverHit = wanted
                        }
                        WmNcMouseLeave, WmMouseMove -> {
                            if (ncHoverHit != 0) ncHoverHit = 0
                        }
                        WmNcLButtonDown -> {
                            val hit = wParam?.let { com.sun.jna.Pointer.nativeValue(it).toInt() } ?: 0
                            if (hit == HtMinButton || hit == HtMaxButton || hit == HtClose) {
                                return com.sun.jna.Pointer.NULL
                            }
                        }
                        WmNcLButtonUp -> {
                            val hit = wParam?.let { com.sun.jna.Pointer.nativeValue(it).toInt() } ?: 0
                            if (hit == HtMaxButton) {
                                val cmd = if (lib.IsZoomed(hWnd)) ScRestore else ScMaximize
                                lib.PostMessageW(hWnd, WmSysCommand, com.sun.jna.Pointer(cmd.toLong()), com.sun.jna.Pointer.NULL)
                                return com.sun.jna.Pointer.NULL
                            }
                            if (hit == HtMinButton) {
                                lib.PostMessageW(hWnd, WmSysCommand, com.sun.jna.Pointer(ScMinimize.toLong()), com.sun.jna.Pointer.NULL)
                                return com.sun.jna.Pointer.NULL
                            }
                            if (hit == HtClose) {
                                closeCallbacks[frame]?.let { cb ->
                                    javax.swing.SwingUtilities.invokeLater { cb() }
                                } ?: lib.PostMessageW(hWnd, WmSysCommand, com.sun.jna.Pointer(0xF060L), com.sun.jna.Pointer.NULL)
                                return com.sun.jna.Pointer.NULL
                            }
                        }
                    }
                    return lib.CallWindowProcW(com.sun.jna.Pointer(prevProc), hWnd, uMsg, wParam, lParam)
                }
            }
            wndProcs[frame] = proc
            lib.SetWindowLongPtrW(hwnd, GwlpWndProc, proc)
        }
    }

    /**
     * Converts an undecorated AWT window into a true borderless Win32 application window
     * (`WS_CAPTION | WS_THICKFRAME | WS_MINIMIZEBOX | WS_MAXIMIZEBOX | WS_SYSMENU`) with
     * `WM_NCCALCSIZE` returning 0 and `WM_NCHITTEST` handling resize edges and `HTMINBUTTON` /
     * `HTMAXBUTTON` so Windows 11 plays native minimize/maximize animations and shows Snap Layouts
     * when hovering the Maximize button.
     */
    fun enableWindowAnimations(frame: Frame) {
        if (!System.getProperty("os.name", "").contains("Windows", ignoreCase = true)) return
        runCatching {
            val hwndLong = com.sun.jna.Native.getComponentID(frame)
            if (hwndLong == 0L) return
            val hwnd = com.sun.jna.Pointer(hwndLong)
            val lib = User32.lib ?: return

            if (!wndProcs.containsKey(frame)) {
                val prevProc = lib.GetWindowLongPtrW(hwnd, GwlpWndProc)
                val proc = object : User32.WndProc {
                    override fun callback(
                        hWnd: com.sun.jna.Pointer,
                        uMsg: Int,
                        wParam: com.sun.jna.Pointer?,
                        lParam: com.sun.jna.Pointer?,
                    ): com.sun.jna.Pointer {
                        when (uMsg) {
                            WmNcCalcSize -> {
                                if (wParam != null && com.sun.jna.Pointer.nativeValue(wParam) != 0L && lParam != null) {
                                    if (lib.IsZoomed(hWnd)) {
                                        // When maximized, inset the client rect by the hidden frame thickness so content doesn't clip off-screen.
                                        val pad = lib.GetSystemMetrics(SmCxSizeFrame) + lib.GetSystemMetrics(SmCxPaddedBorder)
                                        lParam.setInt(0, lParam.getInt(0) + pad)
                                        lParam.setInt(4, lParam.getInt(4) + pad)
                                        lParam.setInt(8, lParam.getInt(8) - pad)
                                        lParam.setInt(12, lParam.getInt(12) - pad)
                                    }
                                    return com.sun.jna.Pointer.NULL
                                }
                            }
                            WmNcHitTest -> {
                                if (lParam != null) {
                                    val packed = com.sun.jna.Pointer.nativeValue(lParam).toInt()
                                    val sx = (packed and 0xFFFF).toShort().toInt()
                                    val sy = ((packed shr 16) and 0xFFFF).toShort().toInt()
                                    val rect = User32.Rect()
                                    if (lib.GetWindowRect(hWnd, rect)) {
                                        val zoomed = lib.IsZoomed(hWnd)
                                        val dpi = runCatching { lib.GetDpiForWindow(hWnd) / 96f }.getOrElse { 1f }.coerceAtLeast(1f)
                                        val uiScale = captionScales[frame] ?: 1f
                                        val pad = if (zoomed) lib.GetSystemMetrics(SmCxSizeFrame) + lib.GetSystemMetrics(SmCxPaddedBorder) else 0
                                        val left = rect.left + pad
                                        val top = rect.top + pad
                                        val right = rect.right - pad
                                        val bottom = rect.bottom - pad
                                        val border = (6f * dpi).toInt().coerceAtLeast(4)
                                        if (!zoomed) {
                                            val onLeft = sx < left + border
                                            val onRight = sx >= right - border
                                            val onTop = sy < top + border
                                            val onBottom = sy >= bottom - border
                                            val edge = when {
                                                onTop && onLeft -> HtTopLeft
                                                onTop && onRight -> HtTopRight
                                                onBottom && onLeft -> HtBottomLeft
                                                onBottom && onRight -> HtBottomRight
                                                onLeft -> HtLeft
                                                onRight -> HtRight
                                                onTop -> HtTop
                                                onBottom -> HtBottom
                                                else -> 0
                                            }
                                            if (edge != 0) {
                                                if (ncHoverHit != 0) ncHoverHit = 0
                                                return com.sun.jna.Pointer(edge.toLong())
                                            }
                                        }
                                        val barH = (TitleBarHeight.value * dpi * uiScale).toInt().coerceAtLeast(24)
                                        val btnW = (46f * dpi * uiScale).toInt().coerceAtLeast(28)
                                        if (sy in top until (top + barH)) {
                                            val hit = when {
                                                sx in (right - 2 * btnW) until (right - btnW) -> HtMaxButton
                                                sx in (right - 3 * btnW) until (right - 2 * btnW) -> HtMinButton
                                                else -> 0
                                            }
                                            if (hit != 0) {
                                                if (ncHoverHit != hit) ncHoverHit = hit
                                                return com.sun.jna.Pointer(hit.toLong())
                                            }
                                        }
                                        if (ncHoverHit != 0) ncHoverHit = 0
                                    }
                                }
                            }
                            WmNcMouseMove -> {
                                val hit = wParam?.let { com.sun.jna.Pointer.nativeValue(it).toInt() } ?: 0
                                val wanted = if (hit == HtMinButton || hit == HtMaxButton) hit else 0
                                if (ncHoverHit != wanted) ncHoverHit = wanted
                            }
                            WmNcMouseLeave, WmMouseMove -> {
                                if (ncHoverHit != 0) ncHoverHit = 0
                            }
                            WmNcLButtonDown -> {
                                val hit = wParam?.let { com.sun.jna.Pointer.nativeValue(it).toInt() } ?: 0
                                if (hit == HtMinButton || hit == HtMaxButton) {
                                    return com.sun.jna.Pointer.NULL
                                }
                            }
                            WmNcLButtonUp -> {
                                val hit = wParam?.let { com.sun.jna.Pointer.nativeValue(it).toInt() } ?: 0
                                if (hit == HtMaxButton) {
                                    val cmd = if (lib.IsZoomed(hWnd)) ScRestore else ScMaximize
                                    lib.PostMessageW(hWnd, WmSysCommand, com.sun.jna.Pointer(cmd.toLong()), com.sun.jna.Pointer.NULL)
                                    return com.sun.jna.Pointer.NULL
                                }
                                if (hit == HtMinButton) {
                                    lib.PostMessageW(hWnd, WmSysCommand, com.sun.jna.Pointer(ScMinimize.toLong()), com.sun.jna.Pointer.NULL)
                                    return com.sun.jna.Pointer.NULL
                                }
                            }
                        }
                        return lib.CallWindowProcW(com.sun.jna.Pointer(prevProc), hWnd, uMsg, wParam, lParam)
                    }
                }
                wndProcs[frame] = proc
                lib.SetWindowLongPtrW(hwnd, GwlpWndProc, proc)
            }

            val style = lib.GetWindowLongPtrW(hwnd, GwlStyle)
            val wanted = (style and WsPopup.inv()) or WsCaption or WsThickFrame or WsSysMenu or WsMinimizeBox or WsMaximizeBox
            if (wanted != style) {
                lib.SetWindowLongPtrW(hwnd, GwlStyle, wanted)
            }
            Dwmapi.lib?.let { dwm ->
                dwm.DwmExtendFrameIntoClientArea(hwnd, Dwmapi.Margins(0, 0, 1, 0))
                val round = com.sun.jna.ptr.IntByReference(DwmwcpRound)
                dwm.DwmSetWindowAttribute(hwnd, DwmwaWindowCornerPreference, round.pointer, 4)
                val border = com.sun.jna.ptr.IntByReference(0x00242424)
                dwm.DwmSetWindowAttribute(hwnd, DwmwaBorderColor, border.pointer, 4)
            }
            lib.SetWindowPos(hwnd, null, 0, 0, 0, 0, SwpNoMove or SwpNoSize or SwpNoZOrder or SwpFrameChanged)
        }
    }

    private object Dwmapi {
        @Suppress("unused")
        class Margins(
            @JvmField var cxLeftWidth: Int = 0,
            @JvmField var cxRightWidth: Int = 0,
            @JvmField var cyTopHeight: Int = 0,
            @JvmField var cyBottomHeight: Int = 0,
        ) : com.sun.jna.Structure() {
            override fun getFieldOrder() = listOf("cxLeftWidth", "cxRightWidth", "cyTopHeight", "cyBottomHeight")
        }

        interface Lib : com.sun.jna.Library {
            fun DwmExtendFrameIntoClientArea(hWnd: com.sun.jna.Pointer, pMarInset: Margins): Int
            fun DwmSetWindowAttribute(hWnd: com.sun.jna.Pointer, dwAttribute: Int, pvAttribute: com.sun.jna.Pointer, cbAttribute: Int): Int
        }

        val lib: Lib? by lazy { runCatching { com.sun.jna.Native.load("dwmapi", Lib::class.java) }.getOrNull() }
    }

    private interface User32 : com.sun.jna.Library {
        @Suppress("unused")
        class Rect : com.sun.jna.Structure() {
            @JvmField var left: Int = 0
            @JvmField var top: Int = 0
            @JvmField var right: Int = 0
            @JvmField var bottom: Int = 0
            override fun getFieldOrder() = listOf("left", "top", "right", "bottom")
        }

        interface WndProc : com.sun.jna.win32.StdCallLibrary.StdCallCallback {
            fun callback(
                hWnd: com.sun.jna.Pointer,
                uMsg: Int,
                wParam: com.sun.jna.Pointer?,
                lParam: com.sun.jna.Pointer?,
            ): com.sun.jna.Pointer
        }

        fun PostMessageW(hWnd: com.sun.jna.Pointer, msg: Int, wParam: com.sun.jna.Pointer, lParam: com.sun.jna.Pointer?): Boolean
        fun GetWindowLongPtrW(hWnd: com.sun.jna.Pointer, nIndex: Int): Long
        fun SetWindowLongPtrW(hWnd: com.sun.jna.Pointer, nIndex: Int, dwNewLong: Long): Long
        fun SetWindowLongPtrW(hWnd: com.sun.jna.Pointer, nIndex: Int, dwNewLong: WndProc): Long
        fun CallWindowProcW(
            lpPrevWndFunc: com.sun.jna.Pointer,
            hWnd: com.sun.jna.Pointer,
            msg: Int,
            wParam: com.sun.jna.Pointer?,
            lParam: com.sun.jna.Pointer?,
        ): com.sun.jna.Pointer
        fun SetWindowPos(hWnd: com.sun.jna.Pointer, hWndInsertAfter: com.sun.jna.Pointer?, x: Int, y: Int, cx: Int, cy: Int, uFlags: Int): Boolean
        fun GetWindowRect(hWnd: com.sun.jna.Pointer, lpRect: Rect): Boolean
        fun GetDpiForWindow(hWnd: com.sun.jna.Pointer): Int
        fun IsZoomed(hWnd: com.sun.jna.Pointer): Boolean
        fun GetSystemMetrics(nIndex: Int): Int

        companion object {
            val lib: User32? by lazy { runCatching { com.sun.jna.Native.load("user32", User32::class.java) }.getOrNull() }
        }
    }

    fun install(frame: Frame, heightPx: Float): Any? {
        if (!nativeSupported) return null
        return runCatching {
            val jbr = jbrClass ?: return null
            val decorations = jbr.getMethod("getWindowDecorations").invoke(null) ?: return null
            val winDecClass = Class.forName("com.jetbrains.WindowDecorations")
            val barInterface = Class.forName("com.jetbrains.WindowDecorations\$CustomTitleBar")
            val bar = winDecClass.getMethod("createCustomTitleBar").invoke(decorations) ?: return null
            barInterface.getMethod("setHeight", Float::class.javaPrimitiveType).invoke(bar, heightPx)
            barInterface.getMethod("putProperty", String::class.java, Any::class.java).invoke(bar, "controls.visible", false)
            winDecClass.getMethod("setCustomTitleBar", Frame::class.java, barInterface).invoke(decorations, frame, bar)
            val forceHitTest = barInterface.getMethod("forceHitTest", Boolean::class.javaPrimitiveType)
            CustomTitleBarHandle(bar, forceHitTest)
        }.getOrNull()
    }
}

/**
 * Caption row drawn by Sonara: a back button when there's somewhere to go back to,
 * an empty stretch that drags the window, and minimise / maximise / close. Transparent, so the
 * page's colour runs to the top of the window.
 */
@Composable
fun FrameWindowScope.ExhaleTitleBar(nativeBar: Any?, windowState: WindowState, onClose: () -> Unit) {
    val focused = LocalWindowInfo.current.isWindowFocused
    val ink = if (ChromeNav.lightCaption) Color.Black else Color.White
    val glyph = ink.copy(alpha = if (focused) 0.9f else 0.42f)
    val back = ChromeNav.back
    val maximized = windowState.placement == WindowPlacement.Maximized

    // Through Windows' own system commands, so minimise and maximise animate as any window's do;
    // straight to the state only where the command can't be sent.
    fun toggleMaximize() {
        if (WindowChrome.sysCommand(window, if (maximized) WindowChrome.ScRestore else WindowChrome.ScMaximize)) return
        windowState.placement = if (maximized) WindowPlacement.Floating else WindowPlacement.Maximized
    }

    fun minimize() {
        if (WindowChrome.sysCommand(window, WindowChrome.ScMinimize)) return
        windowState.isMinimized = true
    }

    val near = remember { MutableInteractionSource() }
    val beside by near.collectIsHoveredAsState()
    val presence by animateFloatAsState(if (ChromeNav.quiet && !beside) 0f else 1f, tween(280), label = "caption_presence")

    Box(
        Modifier
            .fillMaxWidth()
            .height(TitleBarHeight)
            .hoverable(near)
            .graphicsLayer { alpha = presence }
            // The shade that keeps the caption glyphs legible stops at the sidebar, whose glass needs none.
            .drawBehind {
                if (ChromeNav.lightCaption) return@drawBehind
                val from = ChromeNav.sidebarEnd.toPx()
                drawRect(
                    Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.22f), Color.Transparent)),
                    topLeft = Offset(from, 0f),
                    size = Size(size.width - from, size.height),
                )
            },
    ) {
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            @Composable
            fun DragRegion(modifier: Modifier) {
                val handle = nativeBar as? WindowChrome.CustomTitleBarHandle
                if (handle != null) {
                    Box(
                        modifier.pointerInput(handle) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent(PointerEventPass.Main)
                                    handle.forceHitTest(false)
                                }
                            }
                        },
                    )
                } else {
                    var dragStartScreen by remember { mutableStateOf<java.awt.Point?>(null) }
                    var windowStart by remember { mutableStateOf<java.awt.Point?>(null) }
                    Box(
                        modifier
                            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { toggleMaximize() }) }
                            .pointerInput(window) {
                                detectDragGestures(
                                    onDragStart = {
                                        if (windowState.placement == WindowPlacement.Maximized) return@detectDragGestures
                                        dragStartScreen = runCatching { MouseInfo.getPointerInfo().location }.getOrNull()
                                        windowStart = window.location
                                    },
                                    onDragEnd = {
                                        dragStartScreen = null
                                        windowStart = null
                                    },
                                    onDragCancel = {
                                        dragStartScreen = null
                                        windowStart = null
                                    },
                                    onDrag = { _, _ ->
                                        val start = dragStartScreen ?: return@detectDragGestures
                                        val win = windowStart ?: return@detectDragGestures
                                        val now = runCatching { MouseInfo.getPointerInfo().location }.getOrNull() ?: return@detectDragGestures
                                        window.setLocation(win.x + (now.x - start.x), win.y + (now.y - start.y))
                                    },
                                )
                            },
                    )
                }
            }

            // The Music app's sidebar button: at the sidebar's top right while it's out, at the window's
            // left edge once it's hidden.
            val toggle = ChromeNav.sidebarToggle
            if (toggle != null) {
                val end = ChromeNav.sidebarEnd
                val lead = if (end > 0.dp) (end - 46.dp).coerceAtLeast(10.dp) else 10.dp
                DragRegion(Modifier.width(lead).fillMaxHeight())
                CaptionButton(nativeBar, onClick = toggle, width = 38.dp, glyphColor = glyph, glyphSize = 18.dp, rounded = true) { color -> drawSidebar(color) }
                Box(Modifier.width((end - lead - 38.dp).coerceAtLeast(0.dp) + 6.dp))
            }
            if (back != null) {
                // The Music app's back: a round plate of glass, not a caption block.
                CaptionButton(nativeBar, onClick = back, width = 40.dp, glyphColor = glyph, glyphSize = 12.dp, plate = true) { color -> drawBack(color) }
            }
            DragRegion(Modifier.weight(1f).fillMaxHeight())
            CaptionButton(nativeBar, onClick = ::minimize, glyphColor = glyph, ncHover = WindowChrome.ncHoverHit == 8) { color -> drawMinimize(color) }
            CaptionButton(nativeBar, onClick = ::toggleMaximize, glyphColor = glyph, ncHover = WindowChrome.ncHoverHit == 9) { color -> if (maximized) drawRestore(color) else drawMaximize(color) }
            CaptionButton(nativeBar, onClick = onClose, danger = true, glyphColor = glyph, ncHover = WindowChrome.ncHoverHit == 20) { color -> drawClose(color) }
        }
    }
}

@Composable
private fun CaptionButton(
    nativeBar: Any?,
    onClick: () -> Unit,
    width: Dp = 46.dp,
    danger: Boolean = false,
    glyphColor: Color,
    glyphSize: Dp = 10.dp,
    rounded: Boolean = false,
    plate: Boolean = false,
    ncHover: Boolean = false,
    glyph: DrawScope.(Color) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pointerHovered by interaction.collectIsHoveredAsState()
    val hovered = pointerHovered || ncHover
    val pressed by interaction.collectIsPressedAsState()
    val background by animateColorAsState(
        when {
            danger && pressed -> Color(0xFF9B2217)
            danger && hovered -> Color(0xFFC42B1C)
            pressed -> (if (ChromeNav.lightCaption) Color.Black else Color.White).copy(alpha = 0.06f)
            hovered -> (if (ChromeNav.lightCaption) Color.Black else Color.White).copy(alpha = 0.10f)
            else -> Color.Transparent
        },
        tween(90),
        label = "caption_button",
    )
    val tint = if (danger && hovered) Color.White else glyphColor
    val handle = nativeBar as? WindowChrome.CustomTitleBarHandle
    Box(
        Modifier
            .width(width)
            .fillMaxHeight()
            .then(
                if (handle != null) {
                    Modifier.pointerInput(handle) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent(PointerEventPass.Initial)
                                handle.forceHitTest(true)
                            }
                        }
                    }
                } else {
                    Modifier
                },
            )
            // A button inside the sidebar is a rounded plate, like the Music app's, not a caption block.
            .then(if (rounded) Modifier.padding(vertical = 5.dp).clip(RoundedCornerShape(8.dp)) else Modifier)
            .then(
                if (plate) {
                    Modifier
                        .padding(4.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(Color(0xFF2A2A2D).copy(alpha = 0.72f))
                        .border(0.75.dp, Color.White.copy(alpha = 0.14f), androidx.compose.foundation.shape.CircleShape)
                } else {
                    Modifier
                },
            )
            .background(background)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(glyphSize)) { glyph(tint) }
    }
}

/** SF Symbols' sidebar.left: a rounded window with its left third ruled off. */
private fun DrawScope.drawSidebar(color: Color) {
    val s = 1.4.dp.toPx()
    val h = size.height * 0.78f
    val top = (size.height - h) / 2f
    drawRoundRect(color, topLeft = Offset(s / 2, top), size = Size(size.width - s, h), cornerRadius = androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()), style = Stroke(s))
    val rule = size.width * 0.36f
    drawLine(color, Offset(rule, top), Offset(rule, top + h), strokeWidth = s)
    drawLine(color, Offset(size.width * 0.13f, top + h * 0.25f), Offset(rule - size.width * 0.1f, top + h * 0.25f), strokeWidth = s, cap = androidx.compose.ui.graphics.StrokeCap.Round)
    drawLine(color, Offset(size.width * 0.13f, top + h * 0.45f), Offset(rule - size.width * 0.1f, top + h * 0.45f), strokeWidth = s, cap = androidx.compose.ui.graphics.StrokeCap.Round)
}

private fun DrawScope.stroke() = 1.dp.toPx()

private fun DrawScope.drawMinimize(color: Color) {
    drawLine(color, Offset(0f, size.height / 2f), Offset(size.width, size.height / 2f), strokeWidth = stroke())
}

private fun DrawScope.drawMaximize(color: Color) {
    val s = stroke()
    drawRect(color, topLeft = Offset(s / 2, s / 2), size = Size(size.width - s, size.height - s), style = Stroke(s))
}

private fun DrawScope.drawRestore(color: Color) {
    val s = stroke()
    val gap = 2.dp.toPx()
    drawRect(color, topLeft = Offset(s / 2, gap + s / 2), size = Size(size.width - gap - s, size.height - gap - s), style = Stroke(s))
    drawLine(color, Offset(gap, gap), Offset(gap, s / 2), strokeWidth = s)
    drawLine(color, Offset(gap, s / 2), Offset(size.width - s / 2, s / 2), strokeWidth = s)
    drawLine(color, Offset(size.width - s / 2, s / 2), Offset(size.width - s / 2, size.height - gap), strokeWidth = s)
    drawLine(color, Offset(size.width - s / 2, size.height - gap), Offset(size.width - gap, size.height - gap), strokeWidth = s)
}

private fun DrawScope.drawClose(color: Color) {
    val s = stroke()
    drawLine(color, Offset(0f, 0f), Offset(size.width, size.height), strokeWidth = s)
    drawLine(color, Offset(size.width, 0f), Offset(0f, size.height), strokeWidth = s)
}

private fun DrawScope.drawBack(color: Color) {
    val s = stroke() * 1.4f
    drawLine(color, Offset(size.width * 0.72f, 0f), Offset(size.width * 0.22f, size.height / 2f), strokeWidth = s)
    drawLine(color, Offset(size.width * 0.22f, size.height / 2f), Offset(size.width * 0.72f, size.height), strokeWidth = s)
}

/**
 * Edges for resizing an undecorated window (only when not on the JetBrains Runtime): the right and
 * bottom edges and the bottom-right corner. Sizes from the pointer's screen position, so the window
 * moving under the pointer never feeds back into the drag.
 */
@Composable
fun ResizeHandles(window: java.awt.Window) {
    Box(Modifier.fillMaxSize()) {
        ResizeEdge(window, Modifier.align(Alignment.CenterEnd).width(5.dp).fillMaxHeight(), Cursor.E_RESIZE_CURSOR, horizontal = true, vertical = false)
        ResizeEdge(window, Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(5.dp), Cursor.S_RESIZE_CURSOR, horizontal = false, vertical = true)
        ResizeEdge(window, Modifier.align(Alignment.BottomEnd).size(12.dp), Cursor.SE_RESIZE_CURSOR, horizontal = true, vertical = true)
    }
}

@Composable
private fun ResizeEdge(window: java.awt.Window, modifier: Modifier, cursor: Int, horizontal: Boolean, vertical: Boolean) {
    Box(
        modifier
            .pointerHoverIcon(PointerIcon(Cursor(cursor)))
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false).consume()
                    val start = MouseInfo.getPointerInfo()?.location ?: return@awaitEachGesture
                    val startWidth = window.width
                    val startHeight = window.height
                    while (true) {
                        val event = awaitPointerEvent()
                        val now = MouseInfo.getPointerInfo()?.location ?: break
                        val w = if (horizontal) (startWidth + now.x - start.x).coerceAtLeast(window.minimumSize.width) else startWidth
                        val h = if (vertical) (startHeight + now.y - start.y).coerceAtLeast(window.minimumSize.height) else startHeight
                        window.setSize(w, h)
                        event.changes.forEach { it.consume() }
                        if (event.changes.none { it.pressed }) break
                    }
                }
            },
    )
}
