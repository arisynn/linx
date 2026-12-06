package dev.linx.app.runtime

import android.content.Context
import dev.linx.app.nativebridge.LinxAudioBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.TimeUnit

enum class MicInputMode(val nativeValue: Int, val label: String, val subtitle: String) {
    PHONE_MIC(0, "Mic HP", "Mikrofon fisik HP (normal)"),
    SYSTEM_AUDIO(1, "Musik / Audio", "Hanya suara musik & aplikasi desktop (mik HP mati)"),
    MIXED(2, "Mic + Musik", "Gabungkan suara mikrofon HP dan musik desktop")
}

data class LinxAudioState(
    val speakerReady: Boolean = false,
    val microphoneAllowed: Boolean = false,
    val microphoneReady: Boolean = false,
    val micInputMode: MicInputMode = MicInputMode.PHONE_MIC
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
        val mode = _state.value.micInputMode
        LinxAudioBridge.nativeSetMicInputMode(mode.nativeValue)
        val mic = if ((enableMic && allowed) || mode == MicInputMode.SYSTEM_AUDIO) {
            LinxAudioBridge.nativeStartMicServer(File(env.tmpDir, "linx_mic.sock").absolutePath)
        } else {
            // Keep mic socket listening so switching to System Audio / Music Only works live without restart
            LinxAudioBridge.nativeStartMicServer(File(env.tmpDir, "linx_mic.sock").absolutePath)
        }
        _state.value = LinxAudioState(speaker, allowed, mic && (allowed || mode == MicInputMode.SYSTEM_AUDIO), mode)
    }

    @Synchronized
    fun setMicInputMode(mode: MicInputMode) {
        LinxAudioBridge.nativeSetMicInputMode(mode.nativeValue)
        val current = _state.value
        _state.value = current.copy(
            micInputMode = mode,
            microphoneReady = current.speakerReady && (current.microphoneAllowed || mode == MicInputMode.SYSTEM_AUDIO)
        )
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
