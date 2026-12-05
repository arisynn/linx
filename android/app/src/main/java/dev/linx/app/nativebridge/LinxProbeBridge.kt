package dev.linx.app.nativebridge

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class HardwareProbeReport(
    val kgslAvailable: Boolean = false,
    val kgslChipIdHex: String = "0x00000000",
    val kgslGpuName: String = "Unavailable",
    val kgslMmuEnabled: Boolean = false,
    val kgslGmemBytes: Long = 0L,
    val kgslError: String = "",
    val ashmemAvailable: Boolean = false,
    val memfdAvailable: Boolean = false,
    val pageSizeBytes: Long = 4096L,
    val vulkanAvailable: Boolean = false,
    val vulkanDeviceName: String = "Unavailable",
    val vulkanApiVersion: String = "0.0.0",
    val vulkanVendorId: Long = 0L,
    val vulkanError: String = "",
    val eglAvailable: Boolean = false,
    val glVendor: String = "Unavailable",
    val glRenderer: String = "Unavailable",
    val glVersion: String = "Unavailable",
    val isSoftwareRenderer: Boolean = false,
    val privateExecPassed: Boolean = false,
    val privateExecDetail: String = "Not tested"
)

object LinxProbeBridge {
    private val json = Json { ignoreUnknownKeys = true }

    init {
        System.loadLibrary("linx_engine")
    }

    @JvmStatic
    external fun nativeRunHardwareProbe(privateBinDir: String): String

    fun runProbe(privateBinDir: String): HardwareProbeReport {
        val raw = nativeRunHardwareProbe(privateBinDir)
        return runCatching { json.decodeFromString<HardwareProbeReport>(raw) }
            .getOrElse {
                HardwareProbeReport(
                    kgslError = "Probe JSON decode error: ${it.message}",
                    privateExecDetail = raw
                )
            }
    }
}
