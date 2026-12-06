package dev.linx.app.nativebridge

object LinxAudioBridge {
    init {
        System.loadLibrary("linx_engine")
    }

    @JvmStatic
    external fun nativeStartAudioServer(sockPath: String): Boolean

    @JvmStatic
    external fun nativeStopAudioServer()

    @JvmStatic
    external fun nativeStartMicServer(sockPath: String): Boolean

    @JvmStatic
    external fun nativeStopMicServer()

    @JvmStatic
    external fun nativeStartLoopbackServer(sockPath: String): Boolean

    @JvmStatic
    external fun nativeStopLoopbackServer()

    @JvmStatic
    external fun nativeIsMicrophoneRecording(): Boolean
}
