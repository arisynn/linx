package dev.linx.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.linx.app.nativebridge.HardwareProbeReport
import dev.linx.app.runtime.AppIconType
import dev.linx.app.runtime.LinxAppEntry
import dev.linx.app.runtime.RunningLinxApp
import dev.linx.app.ui.theme.LinxColors

@Composable
fun HomeScreen(
    probe: HardwareProbeReport?,
    apps: List<LinxAppEntry>,
    runningApps: List<RunningLinxApp>,
    resolutionLabel: String,
    rootfsInstalled: Boolean,
    storageGranted: Boolean,
    onLaunchApp: (LinxAppEntry) -> Unit,
    onSwitchRunningApp: (RunningLinxApp) -> Unit,
    onCloseRunningApp: (RunningLinxApp) -> Unit,
    onQuickSetupStorage: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LinxColors.Bg)
            .padding(horizontal = 20.dp)
    ) {
        Spacer(modifier = Modifier.height(18.dp))

        // Quiet-Confidence Minimal Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Linx",
                color = LinxColors.TextPrimary,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.5.sp
            )

            Surface(
                onClick = onOpenSettings,
                shape = RoundedCornerShape(999.dp),
                color = LinxColors.Surface,
                border = BorderStroke(0.8.dp, LinxColors.Border)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val ready = probe?.kgslAvailable == true && !probe.isSoftwareRenderer
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (ready) LinxColors.Emerald else LinxColors.Amber)
                    )
                    Spacer(modifier = Modifier.width(7.dp))
                    Text(
                        text = "${shortGpuLabel(probe)} · $resolutionLabel",
                        color = LinxColors.TextSecondary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        // Subtle Setup Card (shown only when base system isn't imported yet)
        if (!rootfsInstalled) {
            Spacer(modifier = Modifier.height(16.dp))
            Card(
                onClick = onOpenSettings,
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = LinxColors.Surface),
                border = BorderStroke(0.8.dp, LinxColors.Border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(LinxColors.Cyan.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = null,
                            tint = LinxColors.Cyan,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Setup Environment",
                            color = LinxColors.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Import system bundle in Settings to unlock apps",
                            color = LinxColors.TextSecondary,
                            fontSize = 12.sp
                        )
                    }
                }
            }
        } else if (!storageGranted) {
            Spacer(modifier = Modifier.height(14.dp))
            Surface(
                onClick = onQuickSetupStorage,
                shape = RoundedCornerShape(16.dp),
                color = LinxColors.Surface,
                border = BorderStroke(0.8.dp, LinxColors.Border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FolderOpen,
                        contentDescription = null,
                        tint = LinxColors.Cyan,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "Enable shared storage (~/storage → /sdcard)",
                        color = LinxColors.TextPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "Grant",
                        color = LinxColors.Cyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        // Active Sessions Strip
        if (runningApps.isNotEmpty()) {
            Spacer(modifier = Modifier.height(20.dp))
            Text(
                text = "Active",
                color = LinxColors.TextSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(modifier = Modifier.height(10.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(runningApps, key = { it.id }) { running ->
                    Surface(
                        onClick = { onSwitchRunningApp(running) },
                        shape = RoundedCornerShape(14.dp),
                        color = LinxColors.Surface,
                        border = BorderStroke(0.8.dp, LinxColors.Border)
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(LinxColors.Emerald)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = running.name,
                                color = LinxColors.TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            IconButton(
                                onClick = { onCloseRunningApp(running) },
                                modifier = Modifier.size(26.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Close",
                                    tint = LinxColors.TextSecondary,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(22.dp))

        Text(
            text = "Apps",
            color = LinxColors.TextSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium
        )
        Spacer(modifier = Modifier.height(12.dp))

        // Clean Minimalist App Grid
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            contentPadding = PaddingValues(bottom = 28.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.weight(1f)
        ) {
            items(apps, key = { it.id }) { app ->
                LinxAppTile(
                    app = app,
                    isRunning = runningApps.any { it.id == app.id },
                    onClick = { onLaunchApp(app) }
                )
            }
        }
    }
}

@Composable
private fun LinxAppTile(
    app: LinxAppEntry,
    isRunning: Boolean,
    onClick: () -> Unit
) {
    val (icon, tint) = appIconAndTint(app.iconType)
    Card(
        onClick = onClick,
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = LinxColors.Surface),
        border = BorderStroke(0.8.dp, if (isRunning) tint.copy(alpha = 0.45f) else LinxColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            tint.copy(alpha = 0.09f),
                            Color.Transparent
                        )
                    )
                )
                .padding(18.dp)
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(15.dp))
                            .background(tint.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = app.name,
                            tint = tint,
                            modifier = Modifier.size(25.dp)
                        )
                    }
                    if (isRunning) {
                        Box(
                            modifier = Modifier
                                .padding(top = 4.dp)
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(LinxColors.Emerald)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(18.dp))
                Text(
                    text = app.name,
                    color = LinxColors.TextPrimary,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = app.subtitle,
                    color = LinxColors.TextSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun StatusBadge(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(0.8.dp, color.copy(alpha = 0.3f))
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

private fun shortGpuLabel(probe: HardwareProbeReport?): String {
    if (probe == null) return "Initializing"
    val raw = probe.kgslGpuName
    return when {
        raw.contains("Adreno 750", ignoreCase = true) -> "Adreno 750"
        raw.contains("Adreno", ignoreCase = true) -> raw.substringBefore(" (")
        probe.vulkanAvailable -> probe.vulkanDeviceName.take(16)
        else -> "System"
    }
}

fun appIconAndTint(type: AppIconType): Pair<ImageVector, Color> = when (type) {
    AppIconType.FIREFOX -> Icons.Rounded.Language to LinxColors.FirefoxOrange
    AppIconType.TERMINAL -> Icons.Rounded.Terminal to LinxColors.TerminalGreen
    AppIconType.TRACKPAD_LAB -> Icons.Rounded.DesktopWindows to LinxColors.Cyan
    AppIconType.GENERIC -> Icons.Rounded.Apps to LinxColors.Cyan
}
