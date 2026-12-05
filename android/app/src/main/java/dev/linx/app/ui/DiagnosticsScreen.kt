package dev.linx.app.ui

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.linx.app.BuildConfig
import dev.linx.app.nativebridge.HardwareProbeReport
import dev.linx.app.runtime.PerformanceProfile
import dev.linx.app.ui.theme.LinxColors

@Composable
fun DiagnosticsScreen(
    probe: HardwareProbeReport?,
    profile: PerformanceProfile,
    rootfsInstalled: Boolean,
    installStatusText: String,
    isInstallingBundle: Boolean,
    trackpadSensitivity: Float,
    naturalScroll: Boolean,
    onSelectProfile: (PerformanceProfile) -> Unit,
    onImportBundle: () -> Unit,
    onSensitivityChange: (Float) -> Unit,
    onNaturalScrollChange: (Boolean) -> Unit,
    onRerunProbe: () -> Unit,
    onExportReport: () -> String
) {
    val clipboard = LocalClipboardManager.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LinxColors.Bg)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "Diagnostics & Settings",
            color = LinxColors.TextPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold
        )

        // Hardware Probe Card
        SectionCard(title = "HARDWARE & GPU PROBE (LIVE JNI)") {
            if (probe == null) {
                Text("Menjalankan probe hardware...", color = LinxColors.TextSecondary, fontSize = 13.sp)
            } else {
                ProbeRow(
                    label = "Device / OS",
                    value = "${Build.MANUFACTURER} ${Build.MODEL} • Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                    ok = true
                )
                ProbeRow(
                    label = "/dev/kgsl-3d0 Direct",
                    value = if (probe.kgslAvailable) {
                        "${probe.kgslGpuName} (${probe.kgslChipIdHex}) • MMU=${probe.kgslMmuEnabled}"
                    } else {
                        "FAIL: ${probe.kgslError}"
                    },
                    ok = probe.kgslAvailable
                )
                ProbeRow(
                    label = "Vulkan Hardware",
                    value = if (probe.vulkanAvailable) {
                        "${probe.vulkanDeviceName} • API ${probe.vulkanApiVersion}"
                    } else {
                        "FAIL: ${probe.vulkanError}"
                    },
                    ok = probe.vulkanAvailable && !probe.isSoftwareRenderer
                )
                ProbeRow(
                    label = "EGL / GLES3",
                    value = if (probe.eglAvailable) {
                        "${probe.glRenderer} (${probe.glVendor})"
                    } else {
                        "Unavailable"
                    },
                    ok = probe.eglAvailable && !probe.isSoftwareRenderer
                )
                ProbeRow(
                    label = "Private Dir ELF execve()",
                    value = probe.privateExecDetail,
                    ok = probe.privateExecPassed
                )
                ProbeRow(
                    label = "IPC & Page Size",
                    value = "ashmem=${probe.ashmemAvailable} • memfd=${probe.memfdAvailable} • page=${probe.pageSizeBytes}B",
                    ok = probe.ashmemAvailable || probe.memfdAvailable
                )
                ProbeRow(
                    label = "GPU-First Policy",
                    value = if (!probe.isSoftwareRenderer) "Hardware GPU Active (No SwiftShader)" else "WARNING: Software Renderer Detected",
                    ok = !probe.isSoftwareRenderer
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = onRerunProbe,
                    colors = ButtonDefaults.buttonColors(containerColor = LinxColors.Cyan, contentColor = LinxColors.Bg),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Re-run Probe", fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(onExportReport())) },
                    border = BorderStroke(1.dp, LinxColors.Border),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Copy Log", color = LinxColors.TextPrimary)
                }
            }
        }

        // RootFS & Bundles Card
        SectionCard(title = "LINUX ROOTFS & BUNDLES (ZERO PROOT)") {
            ProbeRow(
                label = "Arch Linux ARM64 RootFS",
                value = if (rootfsInstalled) "Terpasang (glibc + liblinx_vfs.so + linx-pkg)" else "Belum terpasang • Impor linx-rootfs-base.tar.gz",
                ok = rootfsInstalled
            )
            if (installStatusText.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = installStatusText,
                    color = if (isInstallingBundle) LinxColors.Cyan else LinxColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = onImportBundle,
                enabled = !isInstallingBundle,
                colors = ButtonDefaults.buttonColors(containerColor = LinxColors.Emerald, contentColor = LinxColors.Bg),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (isInstallingBundle) "Mengekstrak Bundle..." else "Import RootFS / App Bundle (.tar.gz)",
                    fontWeight = FontWeight.Bold
                )
            }
        }

        // Performance Profile Card
        SectionCard(title = "LINX ADAPTIVE PROFILE") {
            PerformanceProfile.entries.forEach { item ->
                val selected = item == profile
                Card(
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (selected) LinxColors.Cyan.copy(alpha = 0.14f) else LinxColors.SurfaceElevated
                    ),
                    border = BorderStroke(1.dp, if (selected) LinxColors.Cyan else LinxColors.Border),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clickable { onSelectProfile(item) }
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.label,
                                color = if (selected) LinxColors.Cyan else LinxColors.TextPrimary,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            )
                            Text(
                                text = item.summary,
                                color = LinxColors.TextSecondary,
                                fontSize = 11.sp
                            )
                        }
                        if (selected) {
                            StatusBadge("ACTIVE", LinxColors.Cyan)
                        }
                    }
                }
            }
        }

        // Laptop Trackpad Settings Card
        SectionCard(title = "LAPTOP TRACKPAD CONTROLS") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Sensitivitas Kursor", color = LinxColors.TextPrimary, fontSize = 13.sp)
                Text(
                    text = String.format("%.2fx", trackpadSensitivity),
                    color = LinxColors.Cyan,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
            }
            Slider(
                value = trackpadSensitivity,
                onValueChange = onSensitivityChange,
                valueRange = 0.6f..2.6f,
                colors = SliderDefaults.colors(
                    thumbColor = LinxColors.Cyan,
                    activeTrackColor = LinxColors.Cyan
                )
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Natural 2-Finger Scroll", color = LinxColors.TextPrimary, fontSize = 13.sp)
                    Text("Geser 2 jari searah konten seperti trackpad modern", color = LinxColors.TextSecondary, fontSize = 11.sp)
                }
                Switch(
                    checked = naturalScroll,
                    onCheckedChange = onNaturalScrollChange,
                    colors = SwitchDefaults.colors(checkedThumbColor = LinxColors.Bg, checkedTrackColor = LinxColors.Cyan)
                )
            }
        }

        SectionCard(title = "BUILD INFO") {
            Text(
                text = "Linx v${BuildConfig.VERSION_NAME} (${BuildConfig.APPLICATION_ID}) • Slim APK • Private CI Build",
                color = LinxColors.TextSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp
            )
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = LinxColors.Surface),
        border = BorderStroke(1.dp, LinxColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                color = LinxColors.Cyan,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )
            Spacer(modifier = Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun ProbeRow(label: String, value: String, ok: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top
    ) {
        StatusBadge(
            text = if (ok) "PASS" else "FAIL",
            color = if (ok) LinxColors.Emerald else LinxColors.Rose
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = LinxColors.TextSecondary, fontSize = 11.sp)
            Text(
                text = value,
                color = LinxColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp
            )
        }
    }
}
