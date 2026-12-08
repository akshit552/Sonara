/*
 * Exhale Project Original (2026)
 * ozyern (github.com/ozyern)
 * Licensed Under GPL-3.0 | see git history for contributors
 */

package com.ozyern.exhale.desktop.ui.shell

import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.event.WindowStateListener
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.max
import kotlin.math.min

/**
 * Installs standard overlapped Win32 window styles and subclasses `GWLP_WNDPROC` on Windows
 * fallback frames so DWM plays native Windows 11 minimize, maximize, restore, and close
 * animations, supports hardware-native cursor dragging with Windows 11 Snap Bar, and triggers
 * the Windows 11 Snap Layouts flyout over the maximize button (`HTMAXBUTTON`).
 */
internal object Win32WindowController {

    private interface User32Ex : StdCallLibrary {
        fun GetWindowLongW(hwnd: Pointer, nIndex: Int): Int
        fun SetWindowLongW(hwnd: Pointer, nIndex: Int, dwNewLong: Int): Int
        fun GetWindowLongPtrW(hwnd: Pointer, nIndex: Int): Pointer?
        fun SetWindowLongPtrW(hwnd: Pointer, nIndex: Int, lpfn: WindowProcCallback): Pointer?
        fun SetWindowLongPtrW(hwnd: Pointer, nIndex: Int, lpfn: Pointer): Pointer?
        fun CallWindowProcW(lpPrevWndFunc: Pointer, hwnd: Pointer, uMsg: Int, wParam: Long, lParam: Long): Long
        fun DefWindowProcW(hwnd: Pointer, uMsg: Int, wParam: Long, lParam: Long): Long
        fun SetWindowPos(hwnd: Pointer, hWndInsertAfter: Pointer?, x: Int, y: Int, cx: Int, cy: Int, uFlags: Int): Boolean
        fun PostMessageW(hwnd: Pointer, msg: Int, wParam: Long, lParam: Long): Boolean
        fun SendMessageW(hwnd: Pointer, msg: Int, wParam: Long, lParam: Long): Long
        fun ReleaseCapture(): Boolean
        fun IsZoomed(hwnd: Pointer): Boolean
        fun IsIconic(hwnd: Pointer): Boolean
        fun IsWindow(hwnd: Pointer): Boolean
        fun IsWindowVisible(hwnd: Pointer): Boolean
        fun GetWindowRect(hwnd: Pointer, rect: IntArray): Boolean
        fun GetClientRect(hwnd: Pointer, rect: IntArray): Boolean
        fun MonitorFromWindow(hwnd: Pointer, dwFlags: Int): Pointer?
        fun GetMonitorInfoW(hMonitor: Pointer, lpmi: Memory): Boolean
        fun GetDpiForWindow(hwnd: Pointer): Int
        fun ShowWindow(hwnd: Pointer, nCmdShow: Int): Boolean
        fun SetForegroundWindow(hwnd: Pointer): Boolean
        fun GetCursorPos(point: IntArray): Boolean
        fun ScreenToClient(hwnd: Pointer, point: IntArray): Boolean
        fun GetAsyncKeyState(vKey: Int): Short
        fun GetSystemMetrics(nIndex: Int): Int
        fun EnumChildWindows(hWndParent: Pointer, lpEnumFunc: EnumWindowsCallback, lParam: Pointer?): Boolean
    }

    private interface EnumWindowsCallback : StdCallLibrary.StdCallCallback {
        fun callback(hwnd: Pointer, lParam: Pointer?): Boolean
    }

    private interface DwmapiEx : StdCallLibrary {
        fun DwmSetWindowAttribute(hwnd: Pointer, dwAttribute: Int, pvAttribute: IntByReference, cbAttribute: Int): Int
        fun DwmExtendFrameIntoClientArea(hwnd: Pointer, pMarInset: IntArray): Int
    }

    private interface WindowProcCallback : StdCallLibrary.StdCallCallback {
        fun callback(hwnd: Pointer, uMsg: Int, wParam: Long, lParam: Long): Long
    }

    private class SubclassEntry(
        val hwnd: Pointer,
        val hwndVal: Long,
        val origWndProc: Pointer,
        val callback: WindowProcCallback,
        val frameRef: WeakReference<Frame>,
        @Volatile var stateRef: WeakReference<WindowState>?,
        @Volatile var uiScale: Float = 1f,
        @Volatile var maxBtnLeftPx: Int = -1,
        @Volatile var maxBtnTopPx: Int = -1,
        @Volatile var maxBtnRightPx: Int = -1,
        @Volatile var maxBtnBottomPx: Int = -1,
        @Volatile var stateListenerInstalled: Boolean = false,
        @Volatile var maxButtonPressed: Boolean = false,
        val closing: AtomicBoolean = AtomicBoolean(false),
    )

    private const val GWL_STYLE = -16
    private const val GWLP_WNDPROC = -4

    internal const val WS_POPUP = 0x80000000.toInt()
    internal const val WS_CAPTION = 0x00C00000
    internal const val WS_SYSMENU = 0x00080000
    internal const val WS_THICKFRAME = 0x00040000
    internal const val WS_MINIMIZEBOX = 0x00020000
    internal const val WS_MAXIMIZEBOX = 0x00010000
    internal const val WS_CLIPCHILDREN = 0x02000000
    internal const val WS_CLIPSIBLINGS = 0x04000000

    private const val WM_GETMINMAXINFO = 0x0024
    private const val WM_STYLECHANGING = 0x007C
    private const val WM_NCDESTROY = 0x0082
    private const val WM_NCCALCSIZE = 0x0083
    private const val WM_NCHITTEST = 0x0084
    private const val WM_NCPAINT = 0x0085
    private const val WM_NCACTIVATE = 0x0086
    private const val WM_NCMOUSEMOVE = 0x00A0
    private const val WM_NCLBUTTONDOWN = 0x00A1
    private const val WM_NCLBUTTONUP = 0x00A2
    private const val WM_NCLBUTTONDBLCLK = 0x00A3
    private const val WM_SYSCOMMAND = 0x0112
    private const val WM_MOUSEMOVE = 0x0200
    private const val WM_LBUTTONUP = 0x0202
    private const val WM_NCMOUSELEAVE = 0x02A2
    private const val WM_APP_STARTDRAG = 0x8042

    private const val SC_MINIMIZE = 0xF020L
    private const val SC_MAXIMIZE = 0xF030L
    private const val SC_RESTORE = 0xF120L

    private const val SW_RESTORE = 9

    private const val HTTRANSPARENT = -1L
    private const val HTCLIENT = 1L
    private const val HTMAXBUTTON = 9L
    private const val HTLEFT = 10L
    private const val HTRIGHT = 11L
    private const val HTTOP = 12L
    private const val HTTOPLEFT = 13L
    private const val HTTOPRIGHT = 14L
    private const val HTBOTTOM = 15L
    private const val HTBOTTOMLEFT = 16L
    private const val HTBOTTOMRIGHT = 17L

    private const val VK_LBUTTON = 0x01
    private const val VK_RBUTTON = 0x02
    private const val SM_SWAPBUTTON = 23

    private const val SWP_NOSIZE = 0x0001
    private const val SWP_NOMOVE = 0x0002
    private const val SWP_NOZORDER = 0x0004
    private const val SWP_NOACTIVATE = 0x0010
    private const val SWP_FRAMECHANGED = 0x0020

    private const val MONITOR_DEFAULTTONEAREST = 2
    private const val MONITORINFO_SIZE = 40

    private const val DWMWA_TRANSITIONS_FORCEDISABLED = 3
    private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
    private const val DWMWA_WINDOW_CORNER_PREFERENCE = 33
    private const val DWMWCP_ROUND = 2

    private const val CLOSE_DWM_WAIT_MS = 190
    private const val TRAY_MINIMIZE_WAIT_MS = 180
    private const val CAPTION_BUTTON_WIDTH_DP = 46f
    private const val CAPTION_CONTROLS_RESERVE_DP = 138f

    private val isWindows: Boolean by lazy {
        System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
    }

    private val user32: User32Ex? by lazy {
        if (!isWindows) null else runCatching {
            Native.load("user32", User32Ex::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }.getOrNull()
    }

    private val dwmapi: DwmapiEx? by lazy {
        if (!isWindows) null else runCatching {
            Native.load("dwmapi", DwmapiEx::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }.getOrNull()
    }

    val isSupported: Boolean get() = isWindows && user32 != null

    private val entries = ConcurrentHashMap<Long, SubclassEntry>()
    private val childEntries = ConcurrentHashMap<Long, ChildSubclassEntry>()

    private class ChildSubclassEntry(
        val hwnd: Pointer,
        val hwndVal: Long,
        val parentHwndVal: Long,
        val origWndProc: Pointer,
        val callback: WindowProcCallback,
    )

    private val _maximizeHovered = MutableStateFlow(false)
    val maximizeHovered: StateFlow<Boolean> = _maximizeHovered.asStateFlow()

    internal fun computeOverlappedStyle(currentStyle: Int): Int =
        (currentStyle and WS_POPUP.inv()) or
            WS_CAPTION or
            WS_THICKFRAME or
            WS_MINIMIZEBOX or
            WS_MAXIMIZEBOX or
            WS_SYSMENU or
            WS_CLIPCHILDREN or
            WS_CLIPSIBLINGS

    internal fun clampRectToBounds(rect: IntArray, bounds: IntArray): IntArray = intArrayOf(
        max(rect[0], bounds[0]),
        max(rect[1], bounds[1]),
        min(rect[2], bounds[2]),
        min(rect[3], bounds[3]),
    )

    internal fun hitTestResizeEdge(
        x: Int,
        y: Int,
        winRect: IntArray,
        borderPx: Int,
        captionControlsWidthPx: Int,
    ): Long {
        val left = x < winRect[0] + borderPx
        val right = x >= winRect[2] - borderPx
        val bottom = y >= winRect[3] - borderPx
        val allowTopResize = x < winRect[2] - captionControlsWidthPx
        val top = allowTopResize && y < winRect[1] + borderPx
        return when {
            top && left -> HTTOPLEFT
            bottom && left -> HTBOTTOMLEFT
            bottom && right -> HTBOTTOMRIGHT
            left -> HTLEFT
            right -> HTRIGHT
            top -> HTTOP
            bottom -> HTBOTTOM
            else -> HTCLIENT
        }
    }

    fun install(frame: Frame, windowState: WindowState? = null, uiScale: Float? = null) {
        val u32 = user32 ?: return
        if (!frame.isDisplayable) return
        val hwnd = runCatching { Native.getWindowPointer(frame) }.getOrNull() ?: return
        val hwndVal = Pointer.nativeValue(hwnd)
        if (hwndVal == 0L) return

        val entry = entries[hwndVal] ?: run {
            val cb = createWindowProc(hwndVal)
            val prev = u32.SetWindowLongPtrW(hwnd, GWLP_WNDPROC, cb)
            if (prev == null) return
            val created = SubclassEntry(hwnd, hwndVal, prev, cb, WeakReference(frame), windowState?.let(::WeakReference), uiScale ?: 1f)
            entries[hwndVal] = created
            created
        }

        if (windowState != null) {
            entry.stateRef = WeakReference(windowState)
        }
        if (uiScale != null) {
            entry.uiScale = uiScale
        }
        entry.closing.set(false)
        ensureStateListener(frame, entry)

        val currentStyle = u32.GetWindowLongW(hwnd, GWL_STYLE)
        val targetStyle = computeOverlappedStyle(currentStyle)
        if (currentStyle != targetStyle) {
            u32.SetWindowLongW(hwnd, GWL_STYLE, targetStyle)
        }

        dwmapi?.let { dwm ->
            val zero = IntByReference(0)
            val one = IntByReference(1)
            val round = IntByReference(DWMWCP_ROUND)
            runCatching {
                dwm.DwmSetWindowAttribute(hwnd, DWMWA_TRANSITIONS_FORCEDISABLED, zero, 4)
                dwm.DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, one, 4)
                dwm.DwmSetWindowAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, round, 4)
                dwm.DwmExtendFrameIntoClientArea(hwnd, intArrayOf(1, 1, 1, 1))
            }
        }

        u32.SetWindowPos(hwnd, null, 0, 0, 0, 0, SWP_NOMOVE or SWP_NOSIZE or SWP_NOZORDER or SWP_NOACTIVATE or SWP_FRAMECHANGED)
        subclassChildren(u32, hwnd, hwndVal)
    }

    private fun subclassChildren(u32: User32Ex, parentHwnd: Pointer, parentHwndVal: Long) {
        val enumCb = object : EnumWindowsCallback {
            override fun callback(hwnd: Pointer, lParam: Pointer?): Boolean {
                val childVal = Pointer.nativeValue(hwnd)
                if (childVal != 0L && !childEntries.containsKey(childVal)) {
                    val cb = createChildWindowProc(childVal, parentHwndVal)
                    val prev = u32.SetWindowLongPtrW(hwnd, GWLP_WNDPROC, cb)
                    if (prev != null) {
                        childEntries[childVal] = ChildSubclassEntry(hwnd, childVal, parentHwndVal, prev, cb)
                    }
                }
                return true
            }
        }
        runCatching { u32.EnumChildWindows(parentHwnd, enumCb, null) }
    }

    private fun createChildWindowProc(childVal: Long, parentHwndVal: Long): WindowProcCallback = object : WindowProcCallback {
        override fun callback(hwnd: Pointer, uMsg: Int, wParam: Long, lParam: Long): Long {
            val u32 = user32 ?: return 0L
            val child = childEntries[childVal] ?: return 0L
            return when (uMsg) {
                WM_NCHITTEST -> {
                    val parentEntry = entries[parentHwndVal]
                    if (parentEntry != null) {
                        val screenX = (lParam and 0xFFFFL).toShort().toInt()
                        val screenY = ((lParam shr 16) and 0xFFFFL).toShort().toInt()
                        if (hitTestParentTarget(u32, parentEntry.hwnd, screenX, screenY, parentEntry) != HTCLIENT) {
                            return HTTRANSPARENT
                        }
                    }
                    u32.CallWindowProcW(child.origWndProc, hwnd, uMsg, wParam, lParam)
                }
                WM_NCDESTROY -> {
                    childEntries.remove(childVal)
                    u32.SetWindowLongPtrW(hwnd, GWLP_WNDPROC, child.origWndProc)
                    u32.CallWindowProcW(child.origWndProc, hwnd, uMsg, wParam, lParam)
                }
                else -> u32.CallWindowProcW(child.origWndProc, hwnd, uMsg, wParam, lParam)
            }
        }
    }

    fun setMaximizeButtonBounds(frame: Frame, leftPx: Int, topPx: Int, rightPx: Int, bottomPx: Int) {
        if (!isWindows || !frame.isDisplayable) return
        val hwnd = runCatching { Native.getWindowPointer(frame) }.getOrNull() ?: return
        val hwndVal = Pointer.nativeValue(hwnd)
        val entry = entries[hwndVal] ?: return
        entry.maxBtnLeftPx = leftPx
        entry.maxBtnTopPx = topPx
        entry.maxBtnRightPx = rightPx
        entry.maxBtnBottomPx = bottomPx
        user32?.let { subclassChildren(it, hwnd, hwndVal) }
    }

    fun minimize(frame: Frame, windowState: WindowState) {
        val u32 = user32
        val hwnd = if (u32 != null && frame.isDisplayable) runCatching { Native.getWindowPointer(frame) }.getOrNull() else null
        if (u32 != null && hwnd != null) {
            install(frame, windowState)
            u32.PostMessageW(hwnd, WM_SYSCOMMAND, SC_MINIMIZE, 0L)
        } else {
            windowState.isMinimized = true
        }
    }

    fun toggleMaximize(frame: Frame, windowState: WindowState) {
        val u32 = user32
        val hwnd = if (u32 != null && frame.isDisplayable) runCatching { Native.getWindowPointer(frame) }.getOrNull() else null
        if (u32 != null && hwnd != null) {
            install(frame, windowState)
            val zoomed = windowState.placement == WindowPlacement.Maximized || u32.IsZoomed(hwnd)
            u32.PostMessageW(hwnd, WM_SYSCOMMAND, if (zoomed) SC_RESTORE else SC_MAXIMIZE, 0L)
        } else {
            windowState.placement =
                if (windowState.placement == WindowPlacement.Maximized) WindowPlacement.Floating else WindowPlacement.Maximized
        }
    }

    fun startDrag(frame: Frame): Boolean {
        val u32 = user32 ?: return false
        if (!frame.isDisplayable) return false
        val hwnd = runCatching { Native.getWindowPointer(frame) }.getOrNull() ?: return false
        return u32.PostMessageW(hwnd, WM_APP_STARTDRAG, 0L, 0L)
    }

    private fun handleStartDrag(u32: User32Ex, hwnd: Pointer): Long {
        val primaryVk = if (runCatching { u32.GetSystemMetrics(SM_SWAPBUTTON) != 0 }.getOrDefault(false)) VK_RBUTTON else VK_LBUTTON
        val down = (u32.GetAsyncKeyState(primaryVk).toInt() and 0x8000) != 0
        if (!down) return 0L

        if (u32.IsZoomed(hwnd)) {
            val pt = IntArray(2)
            val maxRect = IntArray(4)
            if (u32.GetCursorPos(pt) && u32.GetWindowRect(hwnd, maxRect)) {
                val maxWidth = max(1, maxRect[2] - maxRect[0])
                val fx = ((pt[0] - maxRect[0]).toFloat() / maxWidth.toFloat()).coerceIn(0.15f, 0.85f)
                val cursorOffsetY = (pt[1] - maxRect[1]).coerceIn(8, 36)
                u32.ShowWindow(hwnd, SW_RESTORE)
                val restored = IntArray(4)
                if (u32.GetWindowRect(hwnd, restored)) {
                    val rw = restored[2] - restored[0]
                    val newX = pt[0] - (rw * fx).toInt()
                    val newY = pt[1] - cursorOffsetY
                    u32.SetWindowPos(hwnd, null, newX, newY, 0, 0, SWP_NOSIZE or SWP_NOZORDER or SWP_NOACTIVATE)
                }
            } else {
                u32.ShowWindow(hwnd, SW_RESTORE)
            }
        }

        u32.ReleaseCapture()
        u32.SendMessageW(hwnd, WM_SYSCOMMAND, 0xF012L /* SC_MOVE + HTCAPTION */, 0L)

        // Ensure Compose/AWT resets any held button state once the modal move loop exits.
        val pt = IntArray(2)
        if (u32.GetCursorPos(pt) && u32.ScreenToClient(hwnd, pt)) {
            val lParam = ((pt[1] and 0xFFFF) shl 16).toLong() or (pt[0] and 0xFFFF).toLong()
            u32.PostMessageW(hwnd, WM_LBUTTONUP, 0L, lParam)
        }
        return 0L
    }

    fun restoreFromTray(frame: Frame, windowState: WindowState) {
        val u32 = user32 ?: return
        if (!frame.isDisplayable) return
        val hwnd = runCatching { Native.getWindowPointer(frame) }.getOrNull() ?: return
        install(frame, windowState)
        if (u32.IsIconic(hwnd) || windowState.isMinimized) {
            windowState.isMinimized = false
            u32.ShowWindow(hwnd, SW_RESTORE)
        }
        u32.SetForegroundWindow(hwnd)
    }

    fun closeWindow(frame: Frame?, closeToTray: Boolean, onHideToTray: () -> Unit, onExitApp: () -> Unit) {
        val u32 = user32
        val hwnd = if (u32 != null && frame != null && frame.isDisplayable) {
            runCatching { Native.getWindowPointer(frame) }.getOrNull()
        } else {
            null
        }
        if (u32 == null || hwnd == null || frame == null || !u32.IsWindowVisible(hwnd) || u32.IsIconic(hwnd)) {
            if (closeToTray) onHideToTray() else onExitApp()
            return
        }

        val entry = entries[Pointer.nativeValue(hwnd)]
        if (entry != null && !entry.closing.compareAndSet(false, true)) return

        if (closeToTray) {
            u32.PostMessageW(hwnd, WM_SYSCOMMAND, SC_MINIMIZE, 0L)
            runOnEdtAfter(TRAY_MINIMIZE_WAIT_MS) {
                entry?.closing?.set(false)
                onHideToTray()
            }
        } else {
            SwingUtilities.invokeLater {
                runCatching { if (frame.isDisplayable) frame.dispose() }
            }
            runOnEdtAfter(CLOSE_DWM_WAIT_MS) { onExitApp() }
        }
    }

    private fun runOnEdtAfter(delayMs: Int, action: () -> Unit) {
        val invoke = {
            val timer = Timer(delayMs) { action() }
            timer.isRepeats = false
            timer.start()
        }
        if (SwingUtilities.isEventDispatchThread()) invoke() else SwingUtilities.invokeLater(invoke)
    }

    private fun ensureStateListener(frame: Frame, entry: SubclassEntry) {
        if (entry.stateListenerInstalled) return
        entry.stateListenerInstalled = true
        frame.addWindowStateListener(WindowStateListener { e ->
            val state = entry.stateRef?.get() ?: return@WindowStateListener
            val next = e.newState
            val minimized = (next and Frame.ICONIFIED) != 0
            if (state.isMinimized != minimized) {
                state.isMinimized = minimized
            }
            if (state.placement != WindowPlacement.Fullscreen) {
                val targetPlacement =
                    if ((next and Frame.MAXIMIZED_BOTH) == Frame.MAXIMIZED_BOTH) WindowPlacement.Maximized
                    else WindowPlacement.Floating
                if (state.placement != targetPlacement) {
                    state.placement = targetPlacement
                }
            }
        })
    }

    private fun createWindowProc(hwndVal: Long): WindowProcCallback = object : WindowProcCallback {
        override fun callback(hwnd: Pointer, uMsg: Int, wParam: Long, lParam: Long): Long {
            val u32 = user32 ?: return 0L
            val entry = entries[hwndVal] ?: return 0L
            return when (uMsg) {
                WM_NCCALCSIZE -> handleNcCalcSize(u32, hwnd, wParam, lParam, entry)
                WM_GETMINMAXINFO -> handleGetMinMaxInfo(u32, hwnd, uMsg, wParam, lParam, entry)
                WM_NCACTIVATE -> {
                    if (!u32.IsIconic(hwnd)) u32.CallWindowProcW(entry.origWndProc, hwnd, uMsg, wParam, -1L)
                    else u32.CallWindowProcW(entry.origWndProc, hwnd, uMsg, wParam, lParam)
                }
                WM_NCPAINT -> {
                    if (!u32.IsIconic(hwnd)) 0L
                    else u32.CallWindowProcW(entry.origWndProc, hwnd, uMsg, wParam, lParam)
                }
                WM_STYLECHANGING -> handleStyleChanging(u32, hwnd, uMsg, wParam, lParam, entry)
                WM_NCHITTEST -> handleNcHitTest(u32, hwnd, uMsg, wParam, lParam, entry)
                WM_NCMOUSEMOVE -> {
                    val overMax = (wParam == HTMAXBUTTON)
                    _maximizeHovered.value = overMax
                    if (!overMax) entry.maxButtonPressed = false
                    u32.CallWindowProcW(entry.origWndProc, hwnd, uMsg, wParam, lParam)
                }
                WM_NCMOUSELEAVE, WM_MOUSEMOVE -> {
                    if (_maximizeHovered.value) _maximizeHovered.value = false
                    entry.maxButtonPressed = false
                    u32.CallWindowProcW(entry.origWndProc, hwnd, uMsg, wParam, lParam)
                }
                WM_APP_STARTDRAG -> handleStartDrag(u32, hwnd)
                WM_NCLBUTTONDOWN -> {
                    if (wParam == HTMAXBUTTON) {
                        entry.maxButtonPressed = true
                        0L
                    } else {
                        u32.CallWindowProcW(entry.origWndProc, hwnd, uMsg, wParam, lParam)
                    }
                }
                WM_NCLBUTTONUP -> {
                    if (wParam == HTMAXBUTTON) {
                        val wasPressed = entry.maxButtonPressed
                        entry.maxButtonPressed = false
                        if (wasPressed) {
                            val zoomed = u32.IsZoomed(hwnd)
                            u32.PostMessageW(hwnd, WM_SYSCOMMAND, if (zoomed) SC_RESTORE else SC_MAXIMIZE, 0L)
                        }
                        0L
                    } else {
                        entry.maxButtonPressed = false
                        u32.CallWindowProcW(entry.origWndProc, hwnd, uMsg, wParam, lParam)
                    }
                }
                WM_NCLBUTTONDBLCLK -> {
                    if (wParam == HTMAXBUTTON) {
                        entry.maxButtonPressed = false
                        val zoomed = u32.IsZoomed(hwnd)
                        u32.PostMessageW(hwnd, WM_SYSCOMMAND, if (zoomed) SC_RESTORE else SC_MAXIMIZE, 0L)
                        0L
                    } else {
                        u32.CallWindowProcW(entry.origWndProc, hwnd, uMsg, wParam, lParam)
                    }
                }
                WM_SYSCOMMAND -> {
                    val cmd = wParam and 0xFFF0L
                    if (cmd == SC_MINIMIZE || cmd == SC_MAXIMIZE || cmd == SC_RESTORE || cmd == 0xF010L /* SC_MOVE */) {
                        u32.DefWindowProcW(hwnd, uMsg, wParam, lParam)
                    } else {
                        u32.CallWindowProcW(entry.origWndProc, hwnd, uMsg, wParam, lParam)
                    }
                }
                WM_NCDESTROY -> {
                    entries.remove(hwndVal)
                    _maximizeHovered.value = false
                    u32.SetWindowLongPtrW(hwnd, GWLP_WNDPROC, entry.origWndProc)
                    u32.CallWindowProcW(entry.origWndProc, hwnd, uMsg, wParam, lParam)
                }
                else -> u32.CallWindowProcW(entry.origWndProc, hwnd, uMsg, wParam, lParam)
            }
        }
    }

    private fun handleNcCalcSize(u32: User32Ex, hwnd: Pointer, wParam: Long, lParam: Long, entry: SubclassEntry): Long {
        if (wParam != 0L && lParam != 0L && u32.IsZoomed(hwnd) && !isFullscreen(entry)) {
            val mi = readMonitorInfo(u32, hwnd)
            if (mi != null) {
                val ptr = Pointer(lParam)
                val clamped = clampRectToBounds(
                    intArrayOf(ptr.getInt(0), ptr.getInt(4), ptr.getInt(8), ptr.getInt(12)),
                    intArrayOf(mi.getInt(20), mi.getInt(24), mi.getInt(28), mi.getInt(32)),
                )
                ptr.setInt(0, clamped[0])
                ptr.setInt(4, clamped[1])
                ptr.setInt(8, clamped[2])
                ptr.setInt(12, clamped[3])
            }
        }
        return 0L
    }

    private fun handleGetMinMaxInfo(
        u32: User32Ex,
        hwnd: Pointer,
        uMsg: Int,
        wParam: Long,
        lParam: Long,
        entry: SubclassEntry,
    ): Long {
        val result = u32.CallWindowProcW(entry.origWndProc, hwnd, uMsg, wParam, lParam)
        if (lParam != 0L) {
            val mi = readMonitorInfo(u32, hwnd)
            if (mi != null) {
                val monLeft = mi.getInt(4)
                val monTop = mi.getInt(8)
                val workLeft = mi.getInt(20)
                val workTop = mi.getInt(24)
                val workRight = mi.getInt(28)
                val workBottom = mi.getInt(32)
                val ptr = Pointer(lParam)
                ptr.setInt(8, workRight - workLeft)
                ptr.setInt(12, workBottom - workTop)
                ptr.setInt(16, workLeft - monLeft)
                ptr.setInt(20, workTop - monTop)
            }
        }
        return result
    }

    private fun handleStyleChanging(
        u32: User32Ex,
        hwnd: Pointer,
        uMsg: Int,
        wParam: Long,
        lParam: Long,
        entry: SubclassEntry,
    ): Long {
        if (wParam.toInt() == GWL_STYLE && lParam != 0L && !entry.closing.get() && !isFullscreen(entry)) {
            val ptr = Pointer(lParam)
            val nextStyle = ptr.getInt(4)
            val fixed = computeOverlappedStyle(nextStyle)
            if (nextStyle != fixed) {
                ptr.setInt(4, fixed)
            }
        }
        return u32.CallWindowProcW(entry.origWndProc, hwnd, uMsg, wParam, lParam)
    }

    private fun hitTestParentTarget(
        u32: User32Ex,
        hwnd: Pointer,
        screenX: Int,
        screenY: Int,
        entry: SubclassEntry,
    ): Long {
        if (isFullscreen(entry)) return HTCLIENT

        val dpi = max(96, runCatching { u32.GetDpiForWindow(hwnd) }.getOrDefault(96))
        val scale = (dpi.toFloat() / 96f) * entry.uiScale

        // Top-right caption buttons: [Minimize 46dp][Maximize 46dp][Close 46dp].
        // Returning HTMAXBUTTON over Maximize enables Windows 11 Snap Layouts on hover and native click/restore.
        val clientPt = intArrayOf(screenX, screenY)
        val clientRect = IntArray(4)
        if (u32.ScreenToClient(hwnd, clientPt) && u32.GetClientRect(hwnd, clientRect)) {
            val cx = clientPt[0]
            val cy = clientPt[1]
            val maxBtnLeft: Int
            val maxBtnTop: Int
            val maxBtnRight: Int
            val maxBtnBottom: Int
            if (entry.maxBtnRightPx > entry.maxBtnLeftPx && entry.maxBtnBottomPx > entry.maxBtnTopPx) {
                maxBtnLeft = entry.maxBtnLeftPx
                maxBtnTop = entry.maxBtnTopPx
                maxBtnRight = entry.maxBtnRightPx
                maxBtnBottom = entry.maxBtnBottomPx
            } else {
                val clientW = clientRect[2]
                val closeW = (CAPTION_BUTTON_WIDTH_DP * scale).toInt()
                maxBtnLeft = clientW - closeW * 2
                maxBtnTop = 0
                maxBtnRight = clientW - closeW
                maxBtnBottom = (TitleBarHeight.value * scale).toInt()
            }
            if (cx in maxBtnLeft until maxBtnRight && cy in maxBtnTop..maxBtnBottom) {
                return HTMAXBUTTON
            }
        }

        if (u32.IsZoomed(hwnd)) return HTCLIENT

        val rect = IntArray(4)
        if (!u32.GetWindowRect(hwnd, rect)) return HTCLIENT

        val borderPx = max(5, (6 * dpi + 48) / 96)
        val captionControlsPx = (CAPTION_CONTROLS_RESERVE_DP * scale).toInt()

        return hitTestResizeEdge(screenX, screenY, rect, borderPx, captionControlsPx)
    }

    private fun handleNcHitTest(
        u32: User32Ex,
        hwnd: Pointer,
        uMsg: Int,
        wParam: Long,
        lParam: Long,
        entry: SubclassEntry,
    ): Long {
        val base = u32.CallWindowProcW(entry.origWndProc, hwnd, uMsg, wParam, lParam)
        if (base != HTCLIENT || isFullscreen(entry)) return base

        val screenX = (lParam and 0xFFFFL).toShort().toInt()
        val screenY = ((lParam shr 16) and 0xFFFFL).toShort().toInt()

        val hit = hitTestParentTarget(u32, hwnd, screenX, screenY, entry)
        if (hit != HTMAXBUTTON && _maximizeHovered.value) {
            _maximizeHovered.value = false
        }
        return hit
    }

    private fun readMonitorInfo(u32: User32Ex, hwnd: Pointer): Memory? {
        val monitor = u32.MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST) ?: return null
        val mi = Memory(MONITORINFO_SIZE.toLong())
        mi.setInt(0, MONITORINFO_SIZE)
        return if (u32.GetMonitorInfoW(monitor, mi)) mi else null
    }

    private fun isFullscreen(entry: SubclassEntry): Boolean {
        if (entry.stateRef?.get()?.placement == WindowPlacement.Fullscreen) return true
        val frame = entry.frameRef.get() ?: return false
        return runCatching {
            GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.any { it.fullScreenWindow === frame }
        }.getOrDefault(false)
    }
}
