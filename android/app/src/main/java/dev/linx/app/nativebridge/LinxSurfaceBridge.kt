package dev.linx.app.nativebridge

import android.graphics.Bitmap
import android.view.Surface

object LinxSurfaceBridge {
    const val IN_MOVE = 1
    const val IN_BTN_DOWN = 2
    const val IN_BTN_UP = 3
    const val IN_CLICK = 4
    const val IN_KEYSYM = 5
    const val IN_FOCUS_WINDOW = 6
    const val IN_CLOSE_WINDOW = 7
    const val IN_SET_VIEWPORT = 8
    const val IN_SET_LAYOUT = 9
    private const val IN_THEME = 10
    private const val IN_DESKTOP = 11
    private const val IN_MENU = 12
    private const val IN_RELEASE = 13
    private const val IN_BROWSER = 14
    private const val IN_DESKTOP_SETTINGS = 15
    private const val IN_SYNC_CLIPBOARD = 16

    init {
        System.loadLibrary("linx_engine")
    }

    @JvmStatic
    external fun nativeBlitXwdToSurface(fbPath: String, cursorPath: String, surface: Surface, cropW: Int, cropH: Int): Int

    @JvmStatic
    external fun nativeCaptureDesktop(fbPath: String, cursorPath: String, width: Int, height: Int, bitmap: Bitmap): Boolean

    @JvmStatic
    external fun nativeReleaseSurfaceRenderer()

    @JvmStatic
    external fun nativeReleaseFb()

    @JvmStatic
    external fun nativeSendInputPacket(sockPath: String, type: Int, a: Int, b: Int, flags: Int): Boolean

    fun sendMove(sockPath: String, x: Int, y: Int) {
        nativeSendInputPacket(sockPath, IN_MOVE, x, y, 0)
    }

    fun sendButtonDown(sockPath: String, x11Button: Int) {
        nativeSendInputPacket(sockPath, IN_BTN_DOWN, x11Button, 0, 0)
    }

    fun sendButtonUp(sockPath: String, x11Button: Int) {
        nativeSendInputPacket(sockPath, IN_BTN_UP, x11Button, 0, 0)
    }

    fun sendClick(sockPath: String, x11Button: Int) {
        nativeSendInputPacket(sockPath, IN_CLICK, x11Button, 0, 0)
    }

    fun sendKeySym(sockPath: String, keysym: Int, mods: Int = 0) {
        nativeSendInputPacket(sockPath, IN_KEYSYM, keysym, mods, 0)
    }

    fun focusWindow(sockPath: String, windowId: Int) {
        nativeSendInputPacket(sockPath, IN_FOCUS_WINDOW, windowId, 0, 0)
    }

    fun closeWindow(sockPath: String, windowId: Int) {
        nativeSendInputPacket(sockPath, IN_CLOSE_WINDOW, windowId, 0, 0)
    }

    fun setViewport(sockPath: String, width: Int, height: Int) {
        nativeSendInputPacket(sockPath, IN_SET_VIEWPORT, width, height, 0)
    }

    fun setLayout(sockPath: String, mode: Int, param: Int = 0) {
        nativeSendInputPacket(sockPath, IN_SET_LAYOUT, mode, param, 0)
    }
    fun setTheme(sockPath: String, light: Boolean) {
        nativeSendInputPacket(sockPath, IN_THEME, if (light) 1 else 0, 0, 0)
    }

    fun toggleDesktop(sockPath: String) {
        nativeSendInputPacket(sockPath, IN_DESKTOP, 0, 0, 0)
    }

    fun toggleMenu(sockPath: String) {
        nativeSendInputPacket(sockPath, IN_MENU, 0, 0, 0)
    }

    fun focusBrowser(sockPath: String) {
        nativeSendInputPacket(sockPath, IN_BROWSER, 0, 0, 0)
    }

    fun releaseButtons(sockPath: String) {
        nativeSendInputPacket(sockPath, IN_RELEASE, 0, 0, 0)
    }
    fun openDesktopSettings(sockPath: String) {
        nativeSendInputPacket(sockPath, IN_DESKTOP_SETTINGS, 0, 0, 0)
    }

    fun syncClipboard(sockPath: String) {
        nativeSendInputPacket(sockPath, IN_SYNC_CLIPBOARD, 0, 0, 0)
    }
}
