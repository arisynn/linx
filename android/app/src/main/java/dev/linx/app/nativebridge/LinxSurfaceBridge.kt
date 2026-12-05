package dev.linx.app.nativebridge

import android.view.Surface

object LinxSurfaceBridge {
    const val IN_MOVE = 1
    const val IN_BTN_DOWN = 2
    const val IN_BTN_UP = 3
    const val IN_CLICK = 4
    const val IN_KEYSYM = 5
    const val IN_FOCUS_WINDOW = 6
    const val IN_CLOSE_WINDOW = 7

    init {
        System.loadLibrary("linx_engine")
    }

    @JvmStatic
    external fun nativeBlitXwdToSurface(fbPath: String, surface: Surface): Int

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
}
