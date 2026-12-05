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
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Warning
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
import dev.linx.app.runtime.PerformanceProfile
import dev.linx.app.runtime.RunningLinxApp
import dev.linx.app.ui.theme.LinxColors

@Composable
fun HomeScreen(
    probe: HardwareProbeReport?,
    apps: List<LinxAppEntry>,
    runningApps: List<RunningLinxApp>,
    profile: PerformanceProfile,
    rootfsInstalled: Boolean,
    onLaunchApp: (LinxAppEntry) -> Unit,
    onSwitchRunningApp: (RunningLinxApp) -> Unit,
    onCloseRunningApp: (RunningLinxApp) -> Unit,
    onOpenDiagnostics: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LinxColors.Bg)
            .padding(horizontal = 16.dp)
    ) {
        Spacer(modifier = Modifier.height(14.dp))

        // Header Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "LINX",
                    color = LinxColors.Cyan,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 2.sp
                )
                Text(
                    text = "Parallel Space • Direct-GPU Linux Hub",
                    color = LinxColors.TextSecondary,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = LinxColors.SurfaceElevated,
                border = BorderStroke(1.dp, LinxColors.Border),
                modifier = Modifier.clickable { onOpenDiagnostics() }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val ok = probe?.kgslAvailable == true && probe.privateExecPassed
                    Icon(
                        imageVector = if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.Memory,
                        contentDescription = null,
                        tint = if (ok) LinxColors.Emerald else LinxColors.Amber,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = if (probe == null) "Probing..." else if (probe.kgslAvailable) "KGSL ${probe.kgslChipIdHex}" else "Probe",
                        color = LinxColors.TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // Engine Status Hero Card
        Card(
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = LinxColors.Surface),
            border = BorderStroke(1.dp, LinxColors.Border),
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onOpenDiagnostics() }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(
                                LinxColors.Cyan.copy(alpha = 0.14f),
                                LinxColors.Emerald.copy(alpha = 0.06f),
                                Color.Transparent
                            )
                        )
                    )
                    .padding(16.dp)
            ) {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = probe?.kgslGpuName ?: "Mendeteksi Hardware GPU...",
                            color = LinxColors.TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        StatusBadge(
                            text = profile.label,
                            color = LinxColors.Cyan
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusBadge(
                            text = if (probe?.privateExecPassed == true) "Zero-PRoot ELF OK" else "Checking Exec",
                            color = if (probe?.privateExecPassed == true) LinxColors.Emerald else LinxColors.Amber
                        )
                        StatusBadge(
                            text = if (rootfsInstalled) "Arch RootFS Ready" else "Slim Core M1",
                            color = if (rootfsInstalled) LinxColors.Emerald else LinxColors.TextSecondary
                        )
                    }
                }
            }
        }

        // Running Apps Switcher Strip (Parallel Space active session strip)
        if (runningApps.isNotEmpty()) {
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "RUNNING APPS (${runningApps.size})",
                color = LinxColors.TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )
            Spacer(modifier = Modifier.height(8.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(runningApps, key = { it.id }) { running ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = LinxColors.SurfaceElevated,
                        border = BorderStroke(1.dp, LinxColors.Cyan.copy(alpha = 0.45f)),
                        modifier = Modifier.clickable { onSwitchRunningApp(running) }
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(LinxColors.Emerald)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text(
                                    text = running.name,
                                    color = LinxColors.TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = running.statusText,
                                    color = LinxColors.TextSecondary,
                                    fontSize = 10.sp
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            IconButton(
                                onClick = { onCloseRunningApp(running) },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Tutup",
                                    tint = LinxColors.TextSecondary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(18.dp))

        Text(
            text = "LINUX APPS",
            color = LinxColors.TextSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp
        )
        Spacer(modifier = Modifier.height(10.dp))

        // App Grid
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            contentPadding = PaddingValues(bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.weight(1f)
        ) {
            items(apps, key = { it.id }) { app ->
                LinxAppCard(
                    app = app,
                    onClick = { onLaunchApp(app) }
                )
            }
        }
    }
}

@Composable
private fun LinxAppCard(
    app: LinxAppEntry,
    onClick: () -> Unit
) {
    val (icon, tint) = appIconAndTint(app.iconType)
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = LinxColors.Surface),
        border = BorderStroke(1.dp, LinxColors.Border),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(tint.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = app.name,
                        tint = tint,
                        modifier = Modifier.size(26.dp)
                    )
                }

                if (!app.isInstalled) {
                    Icon(
                        imageVector = Icons.Rounded.Warning,
                        contentDescription = "Belum terpasang",
                        tint = LinxColors.Amber,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = app.name,
                color = LinxColors.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = app.subtitle,
                color = LinxColors.TextSecondary,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun StatusBadge(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f))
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

fun appIconAndTint(type: AppIconType): Pair<ImageVector, Color> = when (type) {
    AppIconType.FIREFOX -> Icons.Rounded.Language to LinxColors.FirefoxOrange
    AppIconType.TERMINAL -> Icons.Rounded.Terminal to LinxColors.TerminalGreen
    AppIconType.TRACKPAD_LAB -> Icons.Rounded.TouchApp to LinxColors.Cyan
    AppIconType.GENERIC -> Icons.Rounded.Apps to LinxColors.Cyan
}
