package io.github.mangi.nexo.ui.screens.terminal

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.agent.terminal.LinuxDistribution
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentPaths
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentSettingsRepository
import io.github.mangi.nexo.agent.terminal.LinuxFileExplorer
import io.github.mangi.nexo.agent.terminal.ShellProcessSupervisor
import io.github.mangi.nexo.ui.components.NexoMonospace
import io.github.mangi.nexo.ui.components.NexoPreferenceGroupItem
import io.github.mangi.nexo.ui.components.ListEmptyState
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Linux rootfs 只读文件浏览：目录列举与文件读取都经一次性 root Shell 完成，
 * 查看文件时进入屏内查看态，页面返回键先退回列表再退出页面。
 */
@Composable
internal fun LinuxFilesScreen(
    context: Context,
    distribution: String,
    onBack: () -> Unit,
) {
    val appContext = context.applicationContext
    val linuxDistribution = remember(distribution) {
        LinuxDistribution.entries.firstOrNull { it.wireName == distribution }
    }
    val linuxBackend = remember(linuxDistribution) {
        linuxDistribution?.let { LinuxEnvironmentSettingsRepository.backend(appContext, it) }
    }
    val rootfsDir = remember(linuxDistribution, linuxBackend) {
        if (linuxDistribution != null && linuxBackend != null) {
            LinuxEnvironmentPaths.rootfsDir(appContext, linuxDistribution, linuxBackend)
        } else {
            null
        }
    }
    val installed = rootfsDir != null && LinuxEnvironmentPaths.rootfsReady(rootfsDir.absolutePath)

    val shellSupervisor = remember { ShellProcessSupervisor() }
    DisposableEffect(Unit) {
        onDispose { shellSupervisor.beginClosing() }
    }

    var currentPath by remember { mutableStateOf("/") }
    var entries by remember { mutableStateOf<List<LinuxFileExplorer.Entry>?>(null) }
    var listError by remember { mutableStateOf<Int?>(null) }
    var openFilePath by remember { mutableStateOf<String?>(null) }
    var fileResult by remember { mutableStateOf<LinuxFileExplorer.ReadResult?>(null) }
    var richPreviewFile by remember { mutableStateOf<java.io.File?>(null) }

    LaunchedEffect(currentPath, linuxDistribution) {
        val dir = rootfsDir ?: return@LaunchedEffect
        if (!installed) return@LaunchedEffect
        entries = null
        listError = null
        val result = withContext(Dispatchers.IO) {
            LinuxFileExplorer.list(shellSupervisor, dir, currentPath, backend = linuxBackend ?: LinuxEnvironmentPaths.backendOf(dir.absolutePath))
        }
        when (result) {
            is LinuxFileExplorer.ListResult.Success -> entries = result.entries
            LinuxFileExplorer.ListResult.NotDirectory ->
                listError = R.string.linux_files_error_not_directory
            LinuxFileExplorer.ListResult.Unreadable,
            LinuxFileExplorer.ListResult.CommandFailed,
            LinuxFileExplorer.ListResult.NotInstalled ->
                listError = R.string.linux_files_error_unreadable
        }
    }

    LaunchedEffect(openFilePath) {
        val path = openFilePath ?: return@LaunchedEffect
        val dir = rootfsDir ?: return@LaunchedEffect
        fileResult = null
        richPreviewFile = null
        val fileName = path.substringAfterLast('/')
        val mime = android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(fileName.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        val isRichMedia = mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/") ||
            mime == "application/pdf" || mime == "application/zip" ||
            io.github.mangi.nexo.ui.components.isOfficeDocumentKind(
                io.github.mangi.nexo.ui.components.classifyDocumentKind(mime, fileName),
            )
        if (isRichMedia) {
            val hostFile = withContext(Dispatchers.IO) {
                val candidate = java.io.File(dir, path.trimStart('/')).canonicalFile
                val rootCanon = dir.canonicalFile
                val maxPreviewBytes = io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore.current()
                    .fileAttachmentMaxMb.toLong().coerceAtLeast(32L) * 1024L * 1024L
                if (candidate.toPath().startsWith(rootCanon.toPath()) && candidate.isFile && candidate.canRead() &&
                    candidate.length() in 1L..maxPreviewBytes
                ) {
                    candidate
                } else null
            }
            if (hostFile != null) {
                richPreviewFile = hostFile
                return@LaunchedEffect
            }
        }
        fileResult = withContext(Dispatchers.IO) {
            LinuxFileExplorer.readText(shellSupervisor, dir, path, backend = linuxBackend ?: LinuxEnvironmentPaths.backendOf(dir.absolutePath))
        }
    }

    fun closeFile() {
        openFilePath = null
        fileResult = null
        richPreviewFile = null
    }

    // 查看文件时系统返回键与手势返回先退回列表，再退出页面。
    EntryBackHandler(enabled = openFilePath != null, onBack = ::closeFile)

    MiuixScaffoldPage(
        title = stringResource(R.string.linux_files_title),
        onBack = { if (openFilePath != null) closeFile() else onBack() },
    ) {
        when {
            linuxDistribution == null -> {
                item(key = "invalid-distribution") {
                    StateMessage(stringResource(R.string.linux_files_invalid_distribution), Icons.Rounded.ErrorOutline)
                }
            }
            !installed -> {
                item(key = "not-installed") {
                    StateMessage(stringResource(R.string.linux_files_not_installed), Icons.Rounded.Terminal)
                }
            }
            openFilePath != null -> {
                val activeRichFile = richPreviewFile
                if (activeRichFile != null) {
                    val fileName = openFilePath.orEmpty().substringAfterLast('/')
                    val mime = android.webkit.MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(fileName.substringAfterLast('.', "").lowercase())
                        ?: "application/octet-stream"
                    item(key = "viewer-path") { PathBar(openFilePath.orEmpty()) }
                    item(key = "viewer-rich-media") {
                        val source = remember(activeRichFile, fileName, mime) {
                            io.github.mangi.nexo.ui.components.NexoAttachmentSource(
                                uri = android.net.Uri.fromFile(activeRichFile).toString(),
                                label = fileName,
                                mime = mime,
                                byteCount = activeRichFile.length(),
                                validate = { activeRichFile.isFile && activeRichFile.canRead() },
                            )
                        }
                        Card(
                            modifier = Modifier
                                .padding(horizontal = 16.dp)
                                .padding(bottom = 12.dp),
                            insideMargin = PaddingValues(14.dp),
                        ) {
                            io.github.mangi.nexo.ui.components.NexoAttachmentContent(source = source)
                        }
                    }
                } else {
                    item(key = "viewer-path") {
                        PathBar(openFilePath.orEmpty())
                    }
                    when (val result = fileResult) {
                        is LinuxFileExplorer.ReadResult.Text -> {
                            if (result.truncated) {
                                item(key = "viewer-truncated") {
                                    HintText(stringResource(R.string.linux_files_truncated_hint))
                                }
                            }
                            item(key = "viewer-content") {
                                Card(
                                    modifier = Modifier
                                        .padding(horizontal = 16.dp)
                                        .padding(bottom = 12.dp),
                                    insideMargin = PaddingValues(16.dp),
                                ) {
                                    SelectionContainer {
                                        Text(
                                            text = result.content,
                                            style = MiuixTheme.textStyles.footnote1
                                                .copy(fontFamily = NexoMonospace),
                                        )
                                    }
                                }
                            }
                        }
                        LinuxFileExplorer.ReadResult.Binary -> {
                            item(key = "viewer-binary") {
                                StateMessage(stringResource(R.string.linux_files_binary_hint), Icons.AutoMirrored.Rounded.InsertDriveFile)
                            }
                        }
                        LinuxFileExplorer.ReadResult.NotFile -> {
                            item(key = "viewer-not-file") {
                                StateMessage(stringResource(R.string.linux_files_error_not_file), Icons.Rounded.ErrorOutline)
                            }
                        }
                        LinuxFileExplorer.ReadResult.Unreadable,
                        LinuxFileExplorer.ReadResult.CommandFailed,
                        LinuxFileExplorer.ReadResult.NotInstalled -> {
                            item(key = "viewer-error") {
                                StateMessage(stringResource(R.string.linux_files_error_unreadable), Icons.Rounded.ErrorOutline)
                            }
                        }
                        null -> item(key = "viewer-loading") { LoadingRow() }
                    }
                }
            }
            else -> {
                item(key = "path-bar") {
                    PathBar(currentPath)
                }
                val currentEntries = entries
                val hasParent = currentPath != "/"
                if (hasParent) {
                    item(key = "..") {
                        FileRow(
                            name = "../",
                            isDir = true,
                            summary = null,
                            isFirst = true,
                            isLast = currentEntries.isNullOrEmpty() || listError != null,
                            onClick = {
                                currentPath = currentPath.trimEnd('/')
                                    .substringBeforeLast('/')
                                    .ifBlank { "/" }
                            },
                        )
                    }
                }
                when {
                    listError != null -> {
                        item(key = "list-error") {
                            StateMessage(stringResource(listError ?: R.string.linux_files_error_unreadable), Icons.Rounded.ErrorOutline)
                        }
                    }
                    currentEntries == null -> {
                        item(key = "list-loading") { LoadingRow() }
                    }
                    currentEntries.isEmpty() -> {
                        item(key = "list-empty") {
                            StateMessage(stringResource(R.string.linux_files_empty), Icons.Rounded.FolderOpen)
                        }
                    }
                    else -> {
                        itemsIndexed(currentEntries, key = { _, entry -> entry.name }) { index, entry ->
                            FileRow(
                                name = entry.name,
                                isDir = entry.isDir,
                                isFirst = index == 0 && !hasParent,
                                isLast = index == currentEntries.lastIndex,
                                summary = if (entry.isDir) {
                                    null
                                } else {
                                    Formatter.formatShortFileSize(appContext, entry.sizeBytes)
                                },
                                onClick = {
                                    val target = currentPath.trimEnd('/') + "/" + entry.name
                                    if (entry.isDir) {
                                        currentPath = target
                                    } else {
                                        openFilePath = target
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 路径与提示文字和 SmallTitle 同一起点（28.dp）。 */
@Composable
private fun PathBar(path: String) {
    Text(
        text = path,
        style = MiuixTheme.textStyles.body2.copy(fontFamily = NexoMonospace),
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier
            .padding(horizontal = 28.dp)
            .padding(top = 4.dp, bottom = 8.dp),
    )
}

@Composable
private fun StateMessage(message: String, icon: ImageVector) {
    ListEmptyState(title = message, icon = icon)
}

@Composable
private fun LoadingRow() {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        InfiniteProgressIndicator(size = 24.dp)
    }
}

@Composable
private fun HintText(message: String) {
    Text(
        text = message,
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier
            .padding(horizontal = 28.dp)
            .padding(bottom = 8.dp),
    )
}

@Composable
private fun FileRow(
    name: String,
    isDir: Boolean,
    summary: String?,
    isFirst: Boolean,
    isLast: Boolean,
    onClick: () -> Unit,
) {
    NexoPreferenceGroupItem(isFirst = isFirst, isLast = isLast) {
        BasicComponent(
            title = name,
            summary = summary,
            startAction = {
                Icon(
                    imageVector = if (isDir) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile,
                    contentDescription = null,
                    modifier = Modifier.padding(end = 8.dp).size(24.dp),
                    tint = if (isDir) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantActions,
                )
            },
            onClick = onClick,
        )
    }
}
