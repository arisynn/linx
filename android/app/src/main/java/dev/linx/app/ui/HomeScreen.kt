package dev.linx.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.linx.app.nativebridge.HardwareProbeReport
import dev.linx.app.runtime.AppIconType
import dev.linx.app.runtime.LinxAppEntry
import dev.linx.app.ui.theme.LinxColors
import dev.linx.app.ui.theme.LocalLinxDark

@Composable
fun HomeScreen(
    probe: HardwareProbeReport?,
    apps: List<LinxAppEntry>,
    resolutionLabel: String,
    rootfsInstalled: Boolean,
    displayInstalled: Boolean,
    storageGranted: Boolean,
    onLaunchApp: (LinxAppEntry) -> Unit,
    onOpenDesktop: () -> Unit,
    onQuickSetupStorage: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val title = MaterialTheme.typography
    LazyColumn(
        modifier = Modifier.fillMaxSize().background(LinxColors.Bg),
        contentPadding = PaddingValues(start = 20.dp, top = 22.dp, end = 20.dp, bottom = 26.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Linx", style = title.headlineLarge)
                    Text("Linux workspace", color = LinxColors.TextSecondary)
                }
                IconButton(onClick = onOpenSettings) { Icon(Icons.Rounded.Settings, "Settings") }
            }
        }
        item {
            val dark = LocalLinxDark.current
            val color = if (dark) Color(0xff9ae6be) else Color(0xff19604a)
            val sky = if (dark) Color(0xff122638) else Color(0xffe1eee2)
            val land = if (dark) Color(0xff244f4a) else Color(0xffa9cfb8)
            val foreground = if (dark) Color(0xfff3f7f3) else Color(0xff202e2a)
            Box(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.extraLarge)) {
                Canvas(Modifier.matchParentSize()) {
                    drawRect(Brush.verticalGradient(listOf(sky, land)))
                    val sun = Offset(size.width * 0.82f, size.height * 0.40f)
                    drawCircle(color.copy(alpha = if (dark) 0.38f else 0.21f), size.height * 0.29f, sun)
                    drawCircle(color.copy(alpha = 0.24f), size.height * 0.36f, sun,
                               style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
                    drawPath(Path().apply {
                        moveTo(0f, size.height * 0.92f)
                        lineTo(size.width * 0.40f, size.height * 0.79f)
                        lineTo(size.width * 0.61f, size.height * 0.85f)
                        lineTo(size.width * 0.86f, size.height * 0.65f)
                        lineTo(size.width, size.height * 0.74f)
                        lineTo(size.width, size.height)
                        lineTo(0f, size.height)
                        close()
                    }, sky.copy(alpha = 0.45f))
                }
                Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Rounded.DesktopWindows, null, tint = color)
                    Text("Linux desktop", style = title.headlineMedium, color = foreground)
                    Text(
                        if (displayInstalled) "$resolutionLabel · X11"
                        else if (rootfsInstalled) "Import the X11 bundle to open desktop apps."
                        else "Import Arch Linux ARM64 and the X11 bundle to get started.",
                        color = foreground, style = title.bodyMedium,
                        modifier = Modifier.widthIn(max = 270.dp)
                    )
                    Button(onClick = if (displayInstalled) onOpenDesktop else onOpenSettings) {
                        Text(if (displayInstalled) "Open desktop" else "Set up desktop")
                        Spacer(Modifier.width(8.dp))
                        Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, Modifier.size(19.dp))
                    }
                }
            }
        }
        if (!storageGranted) {
            item {
                Surface(onClick = onQuickSetupStorage, color = LinxColors.SurfaceElevated, shape = MaterialTheme.shapes.medium) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.FolderOpen, null, tint = LinxColors.Accent)
                        Spacer(Modifier.width(12.dp))
                        Text("Enable shared storage", Modifier.weight(1f), style = title.titleMedium)
                        Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, tint = LinxColors.Accent)
                    }
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(top = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Apps", Modifier.weight(1f), style = title.titleLarge)
                if (probe?.kgslAvailable == true && !probe.isSoftwareRenderer) {
                    Text("Adreno GPU", color = LinxColors.TextSecondary, style = title.labelMedium)
                }
            }
        }
        items(apps.filter { it.id != "display" }, key = { it.id }) { app ->
            AppRow(app, onClick = { onLaunchApp(app) })
        }
    }
}

@Composable
private fun AppRow(app: LinxAppEntry, onClick: () -> Unit) {
    val glyph = when (app.iconType) {
        AppIconType.FIREFOX -> Icons.Rounded.Language
        AppIconType.TERMINAL -> Icons.Rounded.Terminal
        AppIconType.TRACKPAD_LAB -> Icons.Rounded.DesktopWindows
        else -> Icons.Rounded.Apps
    }
    val tint = if (app.iconType == AppIconType.FIREFOX) LinxColors.FirefoxOrange else LinxColors.Accent
    Surface(onClick = onClick, color = LinxColors.Surface, shape = MaterialTheme.shapes.large) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(46.dp).clip(RoundedCornerShape(14.dp)).background(tint.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) { Icon(glyph, null, tint = tint) }
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text(app.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (app.isInstalled) app.subtitle else "Install in Terminal",
                    color = LinxColors.TextSecondary,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Icon(
                if (app.isInstalled) Icons.AutoMirrored.Rounded.ArrowForward else Icons.Rounded.Download,
                null, tint = LinxColors.TextSecondary, modifier = Modifier.size(21.dp)
            )
        }
    }
}
