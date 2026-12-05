package dev.linx.app.ui

import android.content.Context
import android.os.BatteryManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Splitscreen
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Window
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.linx.app.X11WindowInfo
import dev.linx.app.runtime.AppIconType
import dev.linx.app.runtime.LinxAppEntry
import dev.linx.app.ui.theme.LinxColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DesktopTopPanel(
    windows: List<X11WindowInfo>,
    showDesktopHome: Boolean,
    whiskerOpen: Boolean,
    x11SplitMode: Boolean,
    terminalSplitMode: Boolean,
    isLandscape: Boolean,
    onToggleWhisker: () -> Unit,
    onSelectWindow: (X11WindowInfo) -> Unit,
    onCloseWindow: (X11WindowInfo) -> Unit,
    onToggleX11Split: () -> Unit,
    onSwapX11Split: () -> Unit,
    onToggleTerminalSplit: () -> Unit,
    onToggleShowDesktop: () -> Unit
) {
    val context = LocalContext.current
    var clockText by remember { mutableStateOf("") }
    var batteryPct by remember { mutableIntStateOf(-1) }

    LaunchedEffect(Unit) {
        val fmt = SimpleDateFormat("HH:mm", Locale.US)
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        while (isActive) {
            clockText = fmt.format(Date())
            batteryPct = runCatching {
                bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            }.getOrDefault(-1)
            delay(15_000L)
        }
    }

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
        Surface(
            color = LinxColors.Surface.copy(alpha = 0.96f),
            border = BorderStroke(0.5.dp, LinxColors.Border.copy(alpha = 0.8f)),
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                // XFCE Whisker-style Linx Applications Menu button
                Surface(
                    onClick = onToggleWhisker,
                    shape = RoundedCornerShape(8.dp),
                    color = if (whiskerOpen) LinxColors.Cyan.copy(alpha = 0.22f) else LinxColors.SurfaceElevated,
                    border = BorderStroke(0.7.dp, if (whiskerOpen) LinxColors.Cyan else LinxColors.Border)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Apps,
                            contentDescription = "Applications Menu",
                            tint = LinxColors.Cyan,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Linx",
                            color = LinxColors.TextPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                // Live Window Taskbar Pills
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (windows.isEmpty()) {
                        Text(
                            text = "Desktop",
                            color = LinxColors.TextSecondary,
                            fontSize = 11.sp,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        )
                    } else {
                        windows.forEach { win ->
                            val isActiveWin = win.active && !showDesktopHome
                            Surface(
                                onClick = { onSelectWindow(win) },
                                shape = RoundedCornerShape(7.dp),
                                color = if (isActiveWin) LinxColors.Cyan.copy(alpha = 0.16f) else LinxColors.SurfaceElevated.copy(alpha = 0.7f),
                                border = BorderStroke(
                                    0.7.dp,
                                    if (isActiveWin) LinxColors.Cyan.copy(alpha = 0.7f) else LinxColors.Border.copy(alpha = 0.6f)
                                )
                            ) {
                                Row(
                                    modifier = Modifier.padding(start = 7.dp, end = if (isActiveWin) 4.dp else 7.dp, top = 3.dp, bottom = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = simplifyWindowTitle(win.title),
                                        color = if (isActiveWin) LinxColors.Cyan else LinxColors.TextPrimary,
                                        fontSize = 10.5.sp,
                                        fontWeight = if (isActiveWin) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.width(68.dp)
                                    )
                                    if (isActiveWin) {
                                        Spacer(modifier = Modifier.width(2.dp))
                                        Box(
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .clickable { onCloseWindow(win) }
                                                .padding(2.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Close,
                                                contentDescription = "Close",
                                                tint = LinxColors.Rose,
                                                modifier = Modifier.size(11.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 2-Window X11 Split Screen toggle
                PanelIconChip(
                    icon = Icons.Rounded.Splitscreen,
                    contentDesc = "Split X11 Windows",
                    active = x11SplitMode,
                    onClick = onToggleX11Split
                )

                // Swap panes when X11 Split is active with 2+ windows
                if (x11SplitMode && windows.size >= 2) {
                    PanelIconChip(
                        icon = if (isLandscape) Icons.Rounded.SwapHoriz else Icons.Rounded.SwapVert,
                        contentDesc = "Swap Split Panes",
                        active = false,
                        onClick = onSwapX11Split
                    )
                }

                // Native Display + Terminal Split toggle
                PanelIconChip(
                    icon = Icons.Rounded.Terminal,
                    contentDesc = "Split Terminal",
                    active = terminalSplitMode,
                    tintOverride = if (terminalSplitMode) LinxColors.TerminalGreen else null,
                    onClick = onToggleTerminalSplit
                )

                // Show Desktop Home toggle
                PanelIconChip(
                    icon = Icons.Rounded.DesktopWindows,
                    contentDesc = "Show Desktop",
                    active = showDesktopHome,
                    onClick = onToggleShowDesktop
                )

                // Compact Clock & Battery status
                Text(
                    text = if (batteryPct in 0..100) "$clockText · ${batteryPct}%" else clockText,
                    color = LinxColors.TextSecondary,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(start = 2.dp, end = 2.dp)
                )
            }
        }
    }
}

@Composable
private fun PanelIconChip(
    icon: ImageVector,
    contentDesc: String,
    active: Boolean,
    tintOverride: Color? = null,
    onClick: () -> Unit
) {
    val activeTint = tintOverride ?: LinxColors.Cyan
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(7.dp),
        color = if (active) activeTint.copy(alpha = 0.2f) else Color.Transparent,
        border = if (active) BorderStroke(0.7.dp, activeTint.copy(alpha = 0.75f)) else null
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDesc,
            tint = if (active) activeTint else LinxColors.TextPrimary,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 4.dp).size(15.dp)
        )
    }
}

@Composable
fun DesktopWhiskerMenu(
    apps: List<LinxAppEntry>,
    splitPrompt: Boolean,
    onLaunchGuiApp: (LinxAppEntry) -> Unit,
    onRunCustomCommand: (String) -> Unit,
    onOpenTerminalSplit: () -> Unit,
    onOpenFullTerminal: () -> Unit,
    onOpenFiles: () -> Unit,
    onOpenSettings: () -> Unit,
    onReloadX11: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    var customCmd by remember { mutableStateOf("") }
    val guiApps = remember(apps) {
        apps.filter { it.isInstalled && !it.execCommand.startsWith("builtin:") }
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = LinxColors.Surface.copy(alpha = 0.97f)),
        border = BorderStroke(0.9.dp, LinxColors.Cyan.copy(alpha = 0.45f)),
        modifier = modifier.width(262.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (splitPrompt) "PICK 2ND APP TO SPLIT" else "LINX APPLICATIONS",
                    color = LinxColors.Cyan,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.9.sp
                )
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(onClick = onDismiss)
                        .padding(3.dp)
                ) {
                    Icon(Icons.Rounded.Close, "Close", tint = LinxColors.TextSecondary, modifier = Modifier.size(15.dp))
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Quick Run Command box (XFCE Application Finder style)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedTextField(
                    value = customCmd,
                    onValueChange = { customCmd = it },
                    placeholder = { Text("Run command...", color = LinxColors.TextSecondary, fontSize = 11.5.sp) },
                    singleLine = true,
                    textStyle = TextStyle(color = LinxColors.TextPrimary, fontFamily = FontFamily.Monospace, fontSize = 11.5.sp),
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = LinxColors.Cyan,
                        unfocusedBorderColor = LinxColors.Border,
                        focusedContainerColor = LinxColors.Bg,
                        unfocusedContainerColor = LinxColors.Bg
                    ),
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    onClick = {
                        val cmd = customCmd.trim()
                        if (cmd.isNotEmpty()) {
                            onRunCustomCommand(cmd)
                            customCmd = ""
                        }
                    },
                    shape = RoundedCornerShape(10.dp),
                    color = LinxColors.Cyan
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = "Run",
                        tint = LinxColors.Bg,
                        modifier = Modifier.padding(8.dp).size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Column(
                modifier = Modifier
                    .heightIn(max = 220.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                guiApps.forEach { app ->
                    val (icon, tint) = resolveDesktopAppIcon(app)
                    Surface(
                        onClick = { onLaunchGuiApp(app) },
                        shape = RoundedCornerShape(10.dp),
                        color = LinxColors.SurfaceElevated,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = app.name,
                                    color = LinxColors.TextPrimary,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = app.subtitle,
                                    color = LinxColors.TextSecondary,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = LinxColors.Border.copy(alpha = 0.6f), modifier = Modifier.padding(vertical = 8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                WhiskerFooterBtn(Icons.Rounded.Terminal, "Split Term", LinxColors.TerminalGreen, Modifier.weight(1f), onOpenTerminalSplit)
                WhiskerFooterBtn(Icons.Rounded.Folder, "Files", LinxColors.Cyan, Modifier.weight(1f), onOpenFiles)
            }
            Spacer(modifier = Modifier.height(5.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                WhiskerFooterBtn(Icons.Rounded.Settings, "Settings", LinxColors.TextPrimary, Modifier.weight(1f), onOpenSettings)
                WhiskerFooterBtn(Icons.Rounded.Refresh, "Reload X11", LinxColors.Amber, Modifier.weight(1f), onReloadX11)
            }
            Spacer(modifier = Modifier.height(5.dp))
            WhiskerFooterBtn(Icons.Rounded.Terminal, "Full Terminal Screen", LinxColors.TextSecondary, Modifier.fillMaxWidth(), onOpenFullTerminal)
        }
    }
}

@Composable
private fun WhiskerFooterBtn(
    icon: ImageVector,
    label: String,
    tint: Color,
    modifier: Modifier,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(9.dp),
        color = LinxColors.SurfaceElevated,
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(14.dp))
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = label,
                color = LinxColors.TextPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DesktopHomeLayer(
    apps: List<LinxAppEntry>,
    windows: List<X11WindowInfo>,
    onLaunchGuiApp: (LinxAppEntry) -> Unit,
    onOpenTerminalSplit: () -> Unit,
    onOpenFullTerminal: () -> Unit,
    onOpenFiles: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenWhisker: () -> Unit,
    onToggleSplit: () -> Unit,
    onRestoreWindow: () -> Unit
) {
    val guiApps = remember(apps) {
        apps.filter { it.isInstalled && !it.execCommand.startsWith("builtin:") }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Custom XFCE-style Native Linx Nebula Mesh Wallpaper (zero PNG bloat!)
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(Color(0xFF070B14), Color(0xFF0B1324), Color(0xFF070A12))
                )
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0x3038BDF8), Color.Transparent),
                    center = Offset(size.width * 0.22f, size.height * 0.26f),
                    radius = size.minDimension * 0.65f
                ),
                center = Offset(size.width * 0.22f, size.height * 0.26f),
                radius = size.minDimension * 0.65f
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0x242DD4BF), Color.Transparent),
                    center = Offset(size.width * 0.82f, size.height * 0.72f),
                    radius = size.minDimension * 0.6f
                ),
                center = Offset(size.width * 0.82f, size.height * 0.72f),
                radius = size.minDimension * 0.6f
            )
            val step = 44f
            var y = step
            while (y < size.height) {
                var x = step
                while (x < size.width) {
                    drawCircle(Color(0x12FFFFFF), radius = 1.1f, center = Offset(x, y))
                    x += step
                }
                y += step
            }
        }

        // Desktop Icon Grid (XFCE style)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 52.dp, top = 18.dp, bottom = 84.dp)
        ) {
            if (windows.isNotEmpty()) {
                Surface(
                    onClick = onRestoreWindow,
                    shape = RoundedCornerShape(12.dp),
                    color = LinxColors.Cyan.copy(alpha = 0.14f),
                    border = BorderStroke(0.8.dp, LinxColors.Cyan.copy(alpha = 0.6f)),
                    modifier = Modifier.padding(bottom = 14.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Window, null, tint = LinxColors.Cyan, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "${windows.size} active window(s) — Tap to return",
                            color = LinxColors.Cyan,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                guiApps.forEach { app ->
                    val (icon, tint) = resolveDesktopAppIcon(app)
                    DesktopTile(icon = icon, tint = tint, label = app.name) {
                        onLaunchGuiApp(app)
                    }
                }
                DesktopTile(Icons.Rounded.Terminal, LinxColors.TerminalGreen, "Terminal") {
                    onOpenFullTerminal()
                }
                DesktopTile(Icons.Rounded.Splitscreen, LinxColors.Cyan, "Split Term") {
                    onOpenTerminalSplit()
                }
                DesktopTile(Icons.Rounded.Folder, LinxColors.Amber, "Files") {
                    onOpenFiles()
                }
                DesktopTile(Icons.Rounded.Settings, LinxColors.TextSecondary, "Settings") {
                    onOpenSettings()
                }
            }
        }

        // XFCE-Style Floating Bottom Dock (visible ONLY on Desktop Home!)
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = LinxColors.Surface.copy(alpha = 0.88f),
            border = BorderStroke(0.8.dp, LinxColors.Border),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 14.dp, start = 16.dp, end = 52.dp)
        ) {
            Row(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                DockIconBtn(Icons.Rounded.Apps, LinxColors.Cyan, "Apps", onOpenWhisker)
                guiApps.take(3).forEach { app ->
                    val (icon, tint) = resolveDesktopAppIcon(app)
                    DockIconBtn(icon, tint, app.name) { onLaunchGuiApp(app) }
                }
                DockIconBtn(Icons.Rounded.Terminal, LinxColors.TerminalGreen, "Terminal", onOpenTerminalSplit)
                DockIconBtn(Icons.Rounded.Folder, LinxColors.Amber, "Files", onOpenFiles)
                DockIconBtn(Icons.Rounded.Splitscreen, LinxColors.Cyan, "Split", onToggleSplit)
            }
        }
    }
}

@Composable
private fun DesktopTile(
    icon: ImageVector,
    tint: Color,
    label: String,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(74.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 4.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = LinxColors.Surface.copy(alpha = 0.86f),
            border = BorderStroke(0.8.dp, tint.copy(alpha = 0.4f)),
            modifier = Modifier.size(52.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, label, tint = tint, modifier = Modifier.size(26.dp))
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = label,
            color = LinxColors.TextPrimary,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            lineHeight = 13.sp
        )
    }
}

@Composable
private fun DockIconBtn(
    icon: ImageVector,
    tint: Color,
    desc: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(13.dp),
        color = LinxColors.SurfaceElevated,
        border = BorderStroke(0.7.dp, tint.copy(alpha = 0.35f)),
        modifier = Modifier.size(40.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, desc, tint = tint, modifier = Modifier.size(21.dp))
        }
    }
}

private fun resolveDesktopAppIcon(app: LinxAppEntry): Pair<ImageVector, Color> {
    val lower = app.name.lowercase()
    return when {
        app.iconType == AppIconType.FIREFOX || lower.contains("firefox") ->
            Icons.Rounded.Public to LinxColors.FirefoxOrange
        lower.contains("telegram") ->
            Icons.Rounded.Send to LinxColors.Cyan
        else ->
            Icons.Rounded.Window to LinxColors.Emerald
    }
}

private fun simplifyWindowTitle(raw: String): String {
    val t = raw.trim()
    return when {
        t.contains("Mozilla Firefox", ignoreCase = true) -> "Firefox"
        t.contains("Telegram", ignoreCase = true) -> "Telegram"
        else -> t.substringBefore(" — ").substringBefore(" - ").ifBlank { t }
    }
}
