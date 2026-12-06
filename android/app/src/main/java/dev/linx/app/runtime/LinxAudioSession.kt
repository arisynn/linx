package dev.linx.app.runtime

import android.content.Context
import dev.linx.app.nativebridge.LinxAudioBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.TimeUnit

data class LinxAudioState(
    val speakerReady: Boolean = false,
    val microphoneAllowed: Boolean = false,
    val microphoneReady: Boolean = false
)

object LinxAudioSession {
    private val _state = MutableStateFlow(LinxAudioState())
    val state = _state.asStateFlow()

    fun ensureStarted(context: Context, env: LinxEnvironment) {
        configure(env, env.hasMicrophoneAccess())
        runCatching { LinxSessionService.start(context.applicationContext) }
    }

    @Synchronized
    internal fun configure(env: LinxEnvironment, enableMic: Boolean) {
        env.tmpDir.mkdirs()
        val allowed = env.hasMicrophoneAccess()
        val speaker = LinxAudioBridge.nativeStartAudioServer(File(env.tmpDir, "linx_audio.sock").absolutePath)
        LinxAudioBridge.nativeStartLoopbackServer(File(env.tmpDir, "linx_loopback.sock").absolutePath)
        val mic = if (enableMic && allowed) {
            LinxAudioBridge.nativeStartMicServer(File(env.tmpDir, "linx_mic.sock").absolutePath)
        } else {
            LinxAudioBridge.nativeStopMicServer()
            false
        }
        _state.value = LinxAudioState(speaker, allowed, mic)
    }

    @Synchronized
    fun stop() {
        LinxAudioBridge.nativeStopMicServer()
        LinxAudioBridge.nativeStopLoopbackServer()
        LinxAudioBridge.nativeStopAudioServer()
        _state.value = _state.value.copy(speakerReady = false, microphoneReady = false)
    }

    fun isMicrophoneRecording(): Boolean = LinxAudioBridge.nativeIsMicrophoneRecording()

    fun testLoopback(env: LinxEnvironment): String {
        if (!env.isRootfsInstalled()) return "Import the Arch Linux runtime to test the Linux audio device."
        if (!File(env.rootfsDir, "usr/lib/libasound.so.2").exists()) {
            return "The Linux runtime is missing ALSA. Import a runtime bundle that includes alsa-lib."
        }
        val process = env.runLinuxCommandAsync("exec /usr/bin/linx-audio-check")
            ?: return "Could not open the Linux audio test."
        return try {
            if (!process.waitFor(8, TimeUnit.SECONDS)) return "The microphone or speaker did not respond in time."
            process.inputStream.bufferedReader().use { it.readText().trim() }
                .ifBlank { "The Linux audio test returned no result." }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
