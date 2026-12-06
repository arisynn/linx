package dev.linx.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.automirrored.rounded.NoteAdd
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.linx.app.runtime.RuntimeInstaller
import dev.linx.app.ui.theme.LinxColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipInputStream

private data class FileItemModel(
    val file: File,
    val name: String,
    val isDir: Boolean,
    val sizeBytes: Long,
    val childCount: Int,
    val lastModified: Long
)

private enum class FileClipboardOp { COPY, MOVE }

private data class FileClipboardItem(
    val source: File,
    val op: FileClipboardOp
)

private data class QuickBookmark(
    val label: String,
    val path: String
)

@Composable
fun FilesScreen(
    rootfsDir: File,
    homeDir: File,
    storageGranted: Boolean,
    onRequestStorage: () -> Unit,
    onOpenInTerminal: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val androidClipboard = LocalClipboardManager.current

    val bookmarks = remember(rootfsDir.absolutePath, homeDir.absolutePath) {
        listOf(
            QuickBookmark("Home", homeDir.absolutePath),
            QuickBookmark("Downloads", "/sdcard/Download"),
            QuickBookmark("Shared", "/sdcard"),
            QuickBookmark("RootFS", rootfsDir.absolutePath),
            QuickBookmark("Apps", File(rootfsDir, "usr/share/applications").absolutePath),
            QuickBookmark("Tmp", File(rootfsDir, "tmp").absolutePath)
        )
    }

    var currentPath by rememberSaveable { mutableStateOf(homeDir.absolutePath) }
    var showHidden by rememberSaveable { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var refreshTick by remember { mutableIntStateOf(0) }
    var items by remember { mutableStateOf<List<FileItemModel>>(emptyList()) }
    var statusMessage by remember { mutableStateOf("") }
    var fileClipboard by remember { mutableStateOf<FileClipboardItem?>(null) }
    var pasting by remember { mutableStateOf(false) }
    var showCreateMenu by remember { mutableStateOf(false) }
    var showFolderActions by remember { mutableStateOf(false) }

    // Dialog states
    var createMode by remember { mutableStateOf<String?>(null) } // "folder" | "file"
    var createInput by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<FileItemModel?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<FileItemModel?>(null) }
    var editingFile by remember { mutableStateOf<File?>(null) }
    var editingContent by remember { mutableStateOf("") }

    LaunchedEffect(currentPath, showHidden, refreshTick) {
        val dir = File(currentPath)
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val raw = dir.listFiles().orEmpty()
                raw.asSequence()
                    .filter { showHidden || !it.name.startsWith(".") }
                    .map { f ->
                        val isDir = f.isDirectory
                        val count = if (isDir) runCatching { f.list()?.size ?: 0 }.getOrDefault(0) else 0
                        FileItemModel(
                            file = f,
                            name = f.name,
                            isDir = isDir,
                            sizeBytes = if (isDir) 0L else f.length(),
                            childCount = count,
                            lastModified = f.lastModified()
                        )
                    }
                    .sortedWith(compareBy<FileItemModel>({ !it.isDir }, { it.name.lowercase() }))
                    .toList()
            }.getOrDefault(emptyList())
        }
        items = loaded
    }

    val filteredItems = remember(items, searchQuery) {
        if (searchQuery.isBlank()) items
        else items.filter { it.name.contains(searchQuery.trim(), ignoreCase = true) }
    }

    fun formatDisplayPath(path: String): String {
        val homeAbs = homeDir.absolutePath
        val rootAbs = rootfsDir.absolutePath
        return when {
            path == homeAbs -> "~"
            path.startsWith("$homeAbs/") -> "~/" + path.removePrefix("$homeAbs/")
            path == rootAbs -> "/"
            path.startsWith("$rootAbs/") -> "/" + path.removePrefix("$rootAbs/")
            else -> path
        }
    }

    fun openTextEditor(file: File) {
        if (file.length() > 512 * 1024L) {
            statusMessage = "File too large to edit (> 512 KB)"
            return
        }
        scope.launch {
            val content = withContext(Dispatchers.IO) {
                runCatching { file.readText() }.getOrNull()
            }
            if (content != null) {
                editingFile = file
                editingContent = content
            } else {
                statusMessage = "Cannot read ${file.name}"
            }
        }
    }

    fun pasteClipboardItem() {
        val clip = fileClipboard ?: return
        if (pasting) return
        val destDir = File(currentPath)
        pasting = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatching { pasteFile(clip, destDir) }
                }
                statusMessage = result.getOrElse { "Paste failed: ${it.message}" }
                if (result.isSuccess && clip.op == FileClipboardOp.MOVE && fileClipboard == clip) {
                    fileClipboard = null
                }
                refreshTick++
            } finally {
                pasting = false
            }
        }
    }

    fun extractArchive(archive: File) {
        val destDir = File(currentPath)
        scope.launch {
            statusMessage = "Extracting ${archive.name}..."
            val msg = withContext(Dispatchers.IO) {
                runCatching {
                    val lower = archive.name.lowercase()
                    when {
                        lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> {
                            val res = archive.inputStream().use { RuntimeInstaller.extractTarGz(it, destDir) }
                            if (res.success) "Extracted ${res.entriesExtracted} entries" else res.message
                        }
                        lower.endsWith(".zip") -> {
                            var count = 0
                            val destCanon = destDir.canonicalFile
                            ZipInputStream(archive.inputStream()).use { zis ->
                                var entry = zis.nextEntry
                                while (entry != null) {
                                    val outFile = File(destCanon, entry.name).canonicalFile
                                    check(RuntimeInstaller.containsPath(destCanon, outFile) && outFile != destCanon) {
                                        "Archive entry is outside its destination"
                                    }
                                    check(outFile != archive.canonicalFile) { "The archive would overwrite itself" }
                                    if (entry.isDirectory) {
                                        outFile.mkdirs()
                                    } else {
                                        outFile.parentFile?.mkdirs()
                                        outFile.outputStream().use { zis.copyTo(it) }
                                    }
                                    count++
                                    zis.closeEntry()
                                    entry = zis.nextEntry
                                }
                            }
                            "Extracted $count files"
                        }
                        else -> "Unsupported archive format"
                    }
                }.getOrElse { "Extract error: ${it.message}" }
            }
            statusMessage = msg
            refreshTick++
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LinxColors.Bg)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 20.dp, top = 18.dp, end = 10.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Files", color = LinxColors.TextPrimary, style = MaterialTheme.typography.headlineMedium)
                Text(
                    if (filteredItems.size == 1) "1 item" else "${filteredItems.size} items",
                    color = LinxColors.TextSecondary,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Box {
                FilledTonalButton(onClick = { showCreateMenu = true }) {
                    Icon(Icons.Rounded.Add, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("New")
                }
                DropdownMenu(expanded = showCreateMenu, onDismissRequest = { showCreateMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("Folder") },
                        leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, null) },
                        onClick = {
                            showCreateMenu = false
                            createInput = ""
                            createMode = "folder"
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Text file") },
                        leadingIcon = { Icon(Icons.AutoMirrored.Rounded.NoteAdd, null) },
                        onClick = {
                            showCreateMenu = false
                            createInput = ""
                            createMode = "file"
                        }
                    )
                }
            }
            Box {
                IconButton(onClick = { showFolderActions = true }) {
                    Icon(Icons.Rounded.MoreVert, "Folder actions", tint = LinxColors.TextSecondary)
                }
                DropdownMenu(expanded = showFolderActions, onDismissRequest = { showFolderActions = false }) {
                    DropdownMenuItem(
                        text = { Text(if (showHidden) "Hide hidden files" else "Show hidden files") },
                        leadingIcon = { Icon(if (showHidden) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null) },
                        onClick = { showHidden = !showHidden; showFolderActions = false }
                    )
                    DropdownMenuItem(
                        text = { Text("Open in Terminal") },
                        leadingIcon = { Icon(Icons.Rounded.Terminal, null) },
                        onClick = { showFolderActions = false; onOpenInTerminal(currentPath) }
                    )
                    DropdownMenuItem(
                        text = { Text("Refresh") },
                        leadingIcon = { Icon(Icons.Rounded.Refresh, null) },
                        onClick = { refreshTick++; showFolderActions = false }
                    )
                }
            }
        }

        // Quick-Jump Bookmark Strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            bookmarks.forEach { bm ->
                val active = currentPath == bm.path
                Surface(
                    onClick = {
                        currentPath = bm.path
                        searchQuery = ""
                        statusMessage = ""
                    },
                    shape = RoundedCornerShape(999.dp),
                    color = if (active) LinxColors.Accent.copy(alpha = 0.18f) else LinxColors.Surface,
                    border = BorderStroke(0.8.dp, if (active) LinxColors.Accent else LinxColors.Border)
                ) {
                    Text(
                        text = bm.label,
                        color = if (active) LinxColors.Accent else LinxColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Path Bar + Up Button + Search Box
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                onClick = {
                    val parent = File(currentPath).parentFile
                    if (parent != null && parent.canRead()) {
                        currentPath = parent.absolutePath
                        searchQuery = ""
                    }
                },
                shape = RoundedCornerShape(10.dp),
                color = LinxColors.SurfaceElevated,
                border = BorderStroke(0.8.dp, LinxColors.Border)
            ) {
                Icon(
                    imageVector = Icons.Rounded.ArrowUpward,
                    contentDescription = "Up",
                    tint = LinxColors.Accent,
                    modifier = Modifier.padding(8.dp).size(17.dp)
                )
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = LinxColors.Surface,
                border = BorderStroke(0.8.dp, LinxColors.Border),
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = formatDisplayPath(currentPath),
                    color = LinxColors.TextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Compact Search Filter
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Search in folder...", color = LinxColors.TextSecondary, fontSize = 12.5.sp) },
            leadingIcon = { Icon(Icons.Rounded.Search, null, tint = LinxColors.TextSecondary, modifier = Modifier.size(18.dp)) },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(Icons.Rounded.Close, "Clear", tint = LinxColors.TextSecondary, modifier = Modifier.size(16.dp))
                    }
                }
            },
            singleLine = true,
            textStyle = TextStyle(color = LinxColors.TextPrimary, fontSize = 13.sp),
            shape = RoundedCornerShape(12.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = LinxColors.Accent,
                unfocusedBorderColor = LinxColors.Border,
                focusedContainerColor = LinxColors.Surface,
                unfocusedContainerColor = LinxColors.Surface
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        )

        // Storage permission banner when browsing /sdcard without permission
        if (!storageGranted && currentPath.startsWith("/sdcard")) {
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                onClick = onRequestStorage,
                shape = RoundedCornerShape(12.dp),
                color = LinxColors.Amber.copy(alpha = 0.14f),
                border = BorderStroke(0.8.dp, LinxColors.Amber.copy(alpha = 0.6f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                Text(
                    text = "Tap to grant Android Storage Access to manage /sdcard files",
                    color = LinxColors.Amber,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                )
            }
        }

        // Active Copy/Cut Paste Bar
        fileClipboard?.let { clip ->
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = LinxColors.Accent.copy(alpha = 0.14f),
                border = BorderStroke(0.8.dp, LinxColors.Accent.copy(alpha = 0.6f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "${if (clip.op == FileClipboardOp.MOVE) "Move" else "Copy"}: ${clip.source.name}",
                        color = LinxColors.Accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Surface(
                        onClick = { pasteClipboardItem() },
                        enabled = !pasting,
                        shape = RoundedCornerShape(8.dp),
                        color = LinxColors.Accent
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.ContentPaste, null, tint = LinxColors.OnAccent, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Paste", color = LinxColors.OnAccent, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    IconButton(onClick = { fileClipboard = null }, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Rounded.Close, "Cancel", tint = LinxColors.Accent, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }

        if (statusMessage.isNotBlank()) {
            Text(
                text = statusMessage,
                color = LinxColors.Emerald,
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 5.dp)
            )
        } else {
            Spacer(modifier = Modifier.height(6.dp))
        }

        // File List
        if (filteredItems.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (searchQuery.isNotBlank()) "No matching files" else "Empty folder",
                    color = LinxColors.TextSecondary,
                    fontSize = 13.5.sp
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(filteredItems, key = { it.file.absolutePath }) { item ->
                    FileRowCard(
                        item = item,
                        onOpen = {
                            if (item.isDir) {
                                currentPath = item.file.absolutePath
                                searchQuery = ""
                                statusMessage = ""
                            } else if (isLikelyTextFile(item.name)) {
                                openTextEditor(item.file)
                            } else if (item.name.endsWith(".tar.gz", true) || item.name.endsWith(".tgz", true) || item.name.endsWith(".zip", true)) {
                                extractArchive(item.file)
                            } else {
                                androidClipboard.setText(AnnotatedString(item.file.absolutePath))
                                statusMessage = "Copied path: ${item.name}"
                            }
                        },
                        onEdit = { openTextEditor(item.file) },
                        onCopy = {
                            fileClipboard = FileClipboardItem(item.file, FileClipboardOp.COPY)
                            statusMessage = ""
                        },
                        onMove = {
                            fileClipboard = FileClipboardItem(item.file, FileClipboardOp.MOVE)
                            statusMessage = ""
                        },
                        onRename = {
                            renameTarget = item
                            renameInput = item.name
                        },
                        onCopyPath = {
                            androidClipboard.setText(AnnotatedString(formatDisplayPath(item.file.absolutePath)))
                            statusMessage = "Path copied"
                        },
                        onExtract = { extractArchive(item.file) },
                        onDelete = { deleteTarget = item }
                    )
                }
                item { Spacer(modifier = Modifier.height(16.dp)) }
            }
        }
    }

    // Create Folder / File Dialog
    createMode?.let { mode ->
        AlertDialog(
            onDismissRequest = { createMode = null },
            containerColor = LinxColors.Surface,
            title = {
                Text(
                    text = if (mode == "folder") "New Folder" else "New File",
                    color = LinxColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                OutlinedTextField(
                    value = createInput,
                    onValueChange = { createInput = it },
                    placeholder = { Text(if (mode == "folder") "folder-name" else "notes.txt", color = LinxColors.TextSecondary) },
                    singleLine = true,
                    textStyle = TextStyle(color = LinxColors.TextPrimary, fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val name = createInput.trim()
                        if (name.isNotEmpty() && !name.contains('/')) {
                            val target = File(currentPath, name)
                            val ok = runCatching {
                                if (mode == "folder") target.mkdirs() else target.createNewFile()
                            }.getOrDefault(false)
                            statusMessage = if (ok) "Created $name" else "Could not create $name"
                            refreshTick++
                        }
                        createMode = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = LinxColors.Accent, contentColor = LinxColors.OnAccent)
                ) {
                    Text("Create", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { createMode = null }) {
                    Text("Cancel", color = LinxColors.TextSecondary)
                }
            }
        )
    }

    // Rename Dialog
    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            containerColor = LinxColors.Surface,
            title = { Text("Rename", color = LinxColors.TextPrimary, fontWeight = FontWeight.SemiBold) },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    singleLine = true,
                    textStyle = TextStyle(color = LinxColors.TextPrimary, fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val newName = renameInput.trim()
                        if (newName.isNotEmpty() && !newName.contains('/')) {
                            val dst = File(target.file.parentFile, newName)
                            val ok = runCatching { target.file.renameTo(dst) }.getOrDefault(false)
                            statusMessage = if (ok) "Renamed to $newName" else "Rename failed"
                            refreshTick++
                        }
                        renameTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = LinxColors.Accent, contentColor = LinxColors.OnAccent)
                ) {
                    Text("Rename", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text("Cancel", color = LinxColors.TextSecondary)
                }
            }
        )
    }

    // Delete Confirmation Dialog
    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            containerColor = LinxColors.Surface,
            title = { Text("Delete ${if (target.isDir) "Folder" else "File"}?", color = LinxColors.Rose, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    text = "Permanently delete \"${target.name}\"? This cannot be undone.",
                    color = LinxColors.TextPrimary,
                    fontSize = 13.5.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                runCatching { deleteTree(target.file.toPath()) }.isSuccess
                            }
                            statusMessage = if (ok) "Deleted ${target.name}" else "Delete failed"
                            refreshTick++
                        }
                        deleteTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = LinxColors.Rose, contentColor = Color.White)
                ) {
                    Text("Delete", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text("Cancel", color = LinxColors.TextSecondary)
                }
            }
        )
    }

    // Built-in Quick Text & Code Editor Dialog
    editingFile?.let { file ->
        AlertDialog(
            onDismissRequest = { editingFile = null },
            containerColor = LinxColors.Surface,
            title = {
                Text(
                    text = file.name,
                    color = LinxColors.Accent,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                OutlinedTextField(
                    value = editingContent,
                    onValueChange = { editingContent = it },
                    textStyle = TextStyle(
                        color = LinxColors.TextPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = LinxColors.Accent,
                        unfocusedBorderColor = LinxColors.Border,
                        focusedContainerColor = LinxColors.Bg,
                        unfocusedContainerColor = LinxColors.Bg
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 200.dp, max = 380.dp)
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val toSave = editingContent
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                runCatching { file.writeText(toSave); true }.getOrDefault(false)
                            }
                            statusMessage = if (ok) "Saved ${file.name}" else "Failed to save ${file.name}"
                            refreshTick++
                        }
                        editingFile = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = LinxColors.Accent, contentColor = LinxColors.OnAccent)
                ) {
                    Text("Save", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { editingFile = null }) {
                    Text("Close", color = LinxColors.TextPrimary)
                }
            }
        )
    }
}

@Composable
private fun FileRowCard(
    item: FileItemModel,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onCopy: () -> Unit,
    onMove: () -> Unit,
    onRename: () -> Unit,
    onCopyPath: () -> Unit,
    onExtract: () -> Unit,
    onDelete: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val (icon, tint) = resolveFileIcon(item)
    val subtitle = remember(item) {
        val dateStr = SimpleDateFormat("MMM dd HH:mm", Locale.US).format(Date(item.lastModified))
        if (item.isDir) {
            "${item.childCount} items · $dateStr"
        } else {
            "${formatFileSize(item.sizeBytes)} · $dateStr"
        }
    }
    val isArchive = !item.isDir && (item.name.endsWith(".tar.gz", true) || item.name.endsWith(".tgz", true) || item.name.endsWith(".zip", true))

    Surface(
        shape = RoundedCornerShape(13.dp),
        color = LinxColors.Surface,
        border = BorderStroke(0.6.dp, LinxColors.Border.copy(alpha = 0.7f)),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = tint.copy(alpha = 0.14f),
                modifier = Modifier.size(36.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    color = LinxColors.TextPrimary,
                    fontSize = 13.5.sp,
                    fontWeight = if (item.isDir) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    color = LinxColors.TextSecondary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            Box {
                IconButton(onClick = { menuExpanded = true }, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Rounded.MoreVert, "Actions", tint = LinxColors.TextSecondary, modifier = Modifier.size(18.dp))
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    modifier = Modifier.background(LinxColors.SurfaceElevated)
                ) {
                    if (!item.isDir && item.sizeBytes <= 512 * 1024L) {
                        DropdownMenuItem(
                            text = { Text("Edit / View", color = LinxColors.TextPrimary) },
                            leadingIcon = { Icon(Icons.Rounded.Edit, null, tint = LinxColors.Accent, modifier = Modifier.size(17.dp)) },
                            onClick = { menuExpanded = false; onEdit() }
                        )
                    }
                    if (isArchive) {
                        DropdownMenuItem(
                            text = { Text("Extract Here", color = LinxColors.TextPrimary) },
                            leadingIcon = { Icon(Icons.Rounded.FolderZip, null, tint = LinxColors.Emerald, modifier = Modifier.size(17.dp)) },
                            onClick = { menuExpanded = false; onExtract() }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Copy", color = LinxColors.TextPrimary) },
                        leadingIcon = { Icon(Icons.Rounded.ContentCopy, null, tint = LinxColors.TextPrimary, modifier = Modifier.size(17.dp)) },
                        onClick = { menuExpanded = false; onCopy() }
                    )
                    DropdownMenuItem(
                        text = { Text("Move (Cut)", color = LinxColors.TextPrimary) },
                        leadingIcon = { Icon(Icons.Rounded.ContentCut, null, tint = LinxColors.TextPrimary, modifier = Modifier.size(17.dp)) },
                        onClick = { menuExpanded = false; onMove() }
                    )
                    DropdownMenuItem(
                        text = { Text("Rename", color = LinxColors.TextPrimary) },
                        leadingIcon = { Icon(Icons.Rounded.DriveFileRenameOutline, null, tint = LinxColors.TextPrimary, modifier = Modifier.size(17.dp)) },
                        onClick = { menuExpanded = false; onRename() }
                    )
                    DropdownMenuItem(
                        text = { Text("Copy Path", color = LinxColors.TextPrimary) },
                        leadingIcon = { Icon(Icons.Rounded.Code, null, tint = LinxColors.TextSecondary, modifier = Modifier.size(17.dp)) },
                        onClick = { menuExpanded = false; onCopyPath() }
                    )
                    HorizontalDivider(color = LinxColors.Border.copy(alpha = 0.5f))
                    DropdownMenuItem(
                        text = { Text("Delete", color = LinxColors.Rose) },
                        leadingIcon = { Icon(Icons.Rounded.Delete, null, tint = LinxColors.Rose, modifier = Modifier.size(17.dp)) },
                        onClick = { menuExpanded = false; onDelete() }
                    )
                }
            }
        }
    }
}

@Composable
private fun resolveFileIcon(item: FileItemModel): Pair<ImageVector, Color> {
    if (item.isDir) return Icons.Rounded.Folder to LinxColors.Accent
    val lower = item.name.lowercase()
    return when {
        lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp") || lower.endsWith(".gif") ->
            Icons.Rounded.Image to LinxColors.Amber
        lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") ->
            Icons.Rounded.VideoFile to LinxColors.FirefoxOrange
        lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".ogg") || lower.endsWith(".flac") ->
            Icons.Rounded.AudioFile to LinxColors.Emerald
        lower.endsWith(".tar.gz") || lower.endsWith(".tgz") || lower.endsWith(".zip") || lower.endsWith(".xz") || lower.endsWith(".zst") || lower.endsWith(".apk") ->
            Icons.Rounded.FolderZip to LinxColors.Amber
        isLikelyTextFile(lower) ->
            Icons.Rounded.Code to LinxColors.TerminalGreen
        else ->
            Icons.Rounded.Description to LinxColors.TextSecondary
    }
}

private fun pasteFile(clip: FileClipboardItem, destination: File): String {
    val source = clip.source
    val original = source.toPath()
    val noFollow = LinkOption.NOFOLLOW_LINKS
    check(Files.exists(original, noFollow)) { "Source no longer exists" }
    val destinationDir = destination.canonicalFile.toPath()
    if (Files.isDirectory(original, noFollow)) {
        check(!destinationDir.startsWith(source.canonicalFile.toPath())) {
            "Choose a location outside ${source.name}"
        }
    }
    val move = clip.op == FileClipboardOp.MOVE
    if (move && source.parentFile?.canonicalFile == destination.canonicalFile) return "${source.name} is already here"
    val suffix = if (Files.isDirectory(original, noFollow) || source.extension.isEmpty()) "" else ".${source.extension}"
    val stem = source.name.removeSuffix(suffix)
    var target = destinationDir.resolve(source.name)
    var copyNumber = 1
    while (Files.exists(target, noFollow)) {
        target = destinationDir.resolve("$stem (${copyNumber++})$suffix")
    }
    if (move && runCatching { Files.move(original, target) }.isSuccess) return "Moved to ${target.fileName}"

    val staging = Files.createTempDirectory(destinationDir, ".linx-copy-")
    try {
        val copy = staging.resolve("item")
        Files.walk(original).use { paths ->
            paths.forEach { path ->
                Files.copy(path, copy.resolve(original.relativize(path)), noFollow)
            }
        }
        Files.move(copy, target)
        if (move) deleteTree(original)
        return if (move) "Moved to ${target.fileName}" else "Copied to ${target.fileName}"
    } finally {
        deleteTree(staging)
    }
}

private fun deleteTree(root: Path) {
    Files.walk(root).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
    }
}

private fun isLikelyTextFile(name: String): Boolean {
    val lower = name.lowercase()
    val textExts = listOf(
        ".txt", ".md", ".sh", ".bash", ".py", ".c", ".h", ".cpp", ".kt", ".java",
        ".js", ".ts", ".json", ".yaml", ".yml", ".toml", ".ini", ".conf", ".cfg",
        ".xml", ".html", ".css", ".log", ".desktop", ".list", ".env", ".gitignore"
    )
    if (textExts.any { lower.endsWith(it) }) return true
    return lower in setOf(".bashrc", ".bash_profile", ".profile", "makefile", "dockerfile", "cmakelists.txt")
}

private fun formatFileSize(bytes: Long): String {
    return when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }
}
