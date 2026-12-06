package dev.linx.app.ui

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.linx.app.BuildConfig
import dev.linx.app.nativebridge.HardwareProbeReport
import dev.linx.app.runtime.LinxAudioState
import dev.linx.app.runtime.PerformanceProfile
import dev.linx.app.ui.theme.LinxColors
import dev.linx.app.ui.theme.LinxAppearance

@Composable
fun DiagnosticsScreen(
    appearance: LinxAppearance,
    onAppearanceChange: (LinxAppearance) -> Unit,
    probe: HardwareProbeReport?,
    profile: PerformanceProfile,
    resolvedResolution: String,
    rootfsInstalled: Boolean,
    storageGranted: Boolean,
    audioState: LinxAudioState,
    microphoneRecording: Boolean,
    audioTestRunning: Boolean,
    audioTestResult: String,
    shizukuInstalled: Boolean,
    shizukuAuthorized: Boolean,
    rishReady: Boolean,
    installStatusText: String,
    isInstallingBundle: Boolean,
    trackpadSensitivity: Float,
    naturalScroll: Boolean,
    onSelectProfile: (PerformanceProfile) -> Unit,
    onSetupStorage: () -> Unit,
    onSetupMicrophone: () -> Unit,
    onConnectShizuku: () -> Unit,
    onOpenShizukuApp: () -> Unit,
    onImportBundle: () -> Unit,
    onRunPkgUpgrade: () -> Unit,
    onInstallFirefoxInTerminal: () -> Unit,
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
            .padding(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Settings", style = MaterialTheme.typography.headlineLarge, color = LinxColors.TextPrimary)
            Text("Appearance, display and Linux runtime", color = LinxColors.TextSecondary)
        }
        SettingsGroup(title = "Appearance") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LinxAppearance.entries.forEach { option ->
                    FilterChip(
                        selected = appearance == option,
                        onClick = { onAppearanceChange(option) },
                        label = { Text(option.label) }
                    )
                }
            }
        }

        // Display & Widescreen Resolution
        SettingsGroup(title = "Display ($resolvedResolution)") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PerformanceProfile.entries.forEach { item ->
                    val selected = item == profile
                    Surface(
                        onClick = { onSelectProfile(item) },
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) LinxColors.Accent.copy(alpha = 0.16f) else LinxColors.SurfaceElevated,
                        border = BorderStroke(0.8.dp, if (selected) LinxColors.Accent else LinxColors.Border),
                        modifier = Modifier.weight(1f)
                    ) {
                        Column(
                            modifier = Modifier.padding(vertical = 10.dp, horizontal = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = item.label,
                                color = if (selected) LinxColors.Accent else LinxColors.TextPrimary,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = item.summary,
                                color = LinxColors.TextSecondary,
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            }
        }

        // Trackpad Controls
        SettingsGroup(title = "Trackpad") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Pointer Speed", color = LinxColors.TextPrimary, fontSize = 13.5.sp)
                Text(
                    text = String.format("%.2fx", trackpadSensitivity),
                    color = LinxColors.Accent,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Slider(
                value = trackpadSensitivity,
                onValueChange = onSensitivityChange,
                valueRange = 0.6f..2.6f,
                colors = SliderDefaults.colors(
                    thumbColor = LinxColors.Accent,
                    activeTrackColor = LinxColors.Accent
                )
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Natural Scroll", color = LinxColors.TextPrimary, fontSize = 13.5.sp)
                    Text("Two-finger scroll follows content", color = LinxColors.TextSecondary, fontSize = 11.5.sp)
                }
                Switch(
                    checked = naturalScroll,
                    onCheckedChange = onNaturalScrollChange,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = LinxColors.OnAccent,
                        checkedTrackColor = LinxColors.Accent
                    )
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Tap: left click. Hold or double-tap and drag: left button down. Two fingers: right click, scroll or pinch. Three-finger tap: middle click.",
                color = LinxColors.TextSecondary,
                fontSize = 11.sp
            )
        }

        SettingsGroup(title = "Audio & Microphone") {
            InfoRow(
                label = "Speaker",
                value = if (audioState.speakerReady) "Ready" else "Unavailable",
                healthy = audioState.speakerReady
            )
            InfoRow(
                label = "Microphone",
                value = when {
                    microphoneRecording -> "Recording"
                    audioState.microphoneReady -> "Idle · starts on demand"
                    audioState.microphoneAllowed -> "Unavailable"
                    else -> "Permission needed"
                },
                healthy = audioState.microphoneReady
            )
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onSetupMicrophone,
                enabled = !audioTestRunning,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (audioState.microphoneAllowed) "Test microphone and speaker" else "Allow microphone")
            }
            val testMessage = when {
                audioTestRunning -> "Speak now. Linx will play the recording through the speaker."
                audioTestResult.isNotEmpty() -> audioTestResult
                audioState.microphoneReady -> "Linux apps use the Android microphone and speaker through ALSA."
                else -> "Allow microphone access once to make it available to Linux apps."
            }
            Text(testMessage, color = LinxColors.TextSecondary, style = MaterialTheme.typography.bodyMedium)
        }

        // Storage & Shizuku Integrations
        SettingsGroup(title = "Access & Shizuku") {
            InfoRow(
                label = "Shared Storage",
                value = if (storageGranted) "Active (~/storage → /sdcard)" else "Permission needed",
                healthy = storageGranted
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = onSetupStorage,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(0.8.dp, if (storageGranted) LinxColors.Border else LinxColors.Accent),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (storageGranted) "Refresh ~/storage Symlinks" else "Grant Storage Access (/sdcard)",
                    color = if (storageGranted) LinxColors.TextPrimary else LinxColors.Accent,
                    fontSize = 13.sp
                )
            }

            HorizontalDivider(color = LinxColors.Border.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 12.dp))

            InfoRow(
                label = "Shizuku (rish)",
                value = when {
                    shizukuAuthorized && rishReady -> "Authorized · rish active"
                    shizukuInstalled -> "Installed · Tap Authorize"
                    else -> "Shizuku app not installed"
                },
                healthy = shizukuAuthorized && rishReady
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onConnectShizuku,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.8.dp, LinxColors.Accent),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = when {
                            shizukuAuthorized -> "Test rish Shell"
                            shizukuInstalled -> "Authorize Shizuku"
                            else -> "Get Shizuku"
                        },
                        color = LinxColors.Accent,
                        fontSize = 12.5.sp
                    )
                }
                if (shizukuInstalled) {
                    OutlinedButton(
                        onClick = onOpenShizukuApp,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.8.dp, LinxColors.Border),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Open Shizuku", color = LinxColors.TextPrimary, fontSize = 12.5.sp)
                    }
                }
            }
        }

        // Packages & Runtime Updates
        SettingsGroup(title = "Packages") {
            InfoRow(
                label = "Environment",
                value = if (rootfsInstalled) "Installed (Core synced)" else "Not installed",
                healthy = rootfsInstalled
            )
            if (installStatusText.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = installStatusText,
                    color = if (isInstallingBundle) LinxColors.Accent else LinxColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            if (rootfsInstalled) {
                Button(
                    onClick = onRunPkgUpgrade,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = LinxColors.Accent, contentColor = LinxColors.OnAccent),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Update & Upgrade (pkg upgrade)", fontWeight = FontWeight.SemiBold)
                }
                Spacer(modifier = Modifier.height(8.dp))
            }
            OutlinedButton(
                onClick = onImportBundle,
                enabled = !isInstallingBundle,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(0.8.dp, LinxColors.Border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (isInstallingBundle) "Extracting..." else "Import Bundle (.tar.gz)",
                    color = LinxColors.TextPrimary,
                    fontSize = 13.sp
                )
            }
            if (rootfsInstalled) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onInstallFirefoxInTerminal,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.8.dp, LinxColors.Border),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Install / Repair Firefox via pkg", color = LinxColors.TextPrimary, fontSize = 13.sp)
                }
            }
        }

        // Compact System Info
        SettingsGroup(title = "System") {
            InfoRow("Device", "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}", true)
            HorizontalDivider(color = LinxColors.Border.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
            InfoRow(
                "Graphics",
                probe?.kgslGpuName ?: "Detecting...",
                probe?.kgslAvailable == true && !probe.isSoftwareRenderer
            )
            HorizontalDivider(color = LinxColors.Border.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
            InfoRow(
                "Vulkan",
                if (probe?.vulkanAvailable == true) "${probe.vulkanDeviceName} (${probe.vulkanApiVersion})" else "Unavailable",
                probe?.vulkanAvailable == true
            )
            HorizontalDivider(color = LinxColors.Border.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
            Spacer(modifier = Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = onRerunProbe,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.8.dp, LinxColors.Border),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Refresh", color = LinxColors.TextPrimary, fontSize = 12.5.sp)
                }
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(onExportReport())) },
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.8.dp, LinxColors.Border),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Copy Info", color = LinxColors.TextPrimary, fontSize = 12.5.sp)
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        SettingsGroup(title = "About Linx") {
            Text("Developed by Karisyono", style = MaterialTheme.typography.titleMedium, color = LinxColors.TextPrimary)
            Text("Linx ${BuildConfig.VERSION_NAME} · ARM64", color = LinxColors.TextSecondary)
        }

    }
}

@Composable
private fun SettingsGroup(
    title: String,
    content: @Composable () -> Unit
) {
    Column {
        Text(
            text = title,
            color = LinxColors.TextSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
        )
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = LinxColors.Surface),
            border = BorderStroke(0.8.dp, LinxColors.Border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                content()
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String, healthy: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (healthy) LinxColors.Emerald else LinxColors.Amber)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(label, color = LinxColors.TextSecondary, fontSize = 13.sp)
        }
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            color = LinxColors.TextPrimary,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium
        )
    }
}
