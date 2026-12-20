package io.github.mangi.nexo.ui.screens.terminal

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import android.content.ClipData
import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoMonospace
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactFilter
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandle
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleKind
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun artifactBusKindLabel(kind: ArtifactHandleKind): String = when (kind) {
    ArtifactHandleKind.ANDROID_ATTACHMENT -> "Android"
    ArtifactHandleKind.WORKSPACE_FILE -> "Ubuntu"
    ArtifactHandleKind.LOCAL_PORT -> "本地端口"
    ArtifactHandleKind.BROWSER_TAB -> "浏览器"
    ArtifactHandleKind.PLUGIN_PAGE -> "插件 2.0"
    ArtifactHandleKind.VIRTUAL_DISPLAY -> "虚拟屏"
    ArtifactHandleKind.MEDIA_REF -> "媒体"
}

internal fun artifactBusKindTone(kind: ArtifactHandleKind): NexoStatusTone = when (kind) {
    ArtifactHandleKind.WORKSPACE_FILE -> NexoStatusTone.Positive
    ArtifactHandleKind.ANDROID_ATTACHMENT, ArtifactHandleKind.MEDIA_REF -> NexoStatusTone.Neutral
    ArtifactHandleKind.BROWSER_TAB, ArtifactHandleKind.PLUGIN_PAGE -> NexoStatusTone.Positive
    ArtifactHandleKind.LOCAL_PORT, ArtifactHandleKind.VIRTUAL_DISPLAY -> NexoStatusTone.Warning
}

internal fun artifactBusCopyableTarget(handle: ArtifactHandle): String =
    handle.hostPath?.takeIf(String::isNotBlank)
        ?: handle.guestPath?.takeIf(String::isNotBlank)
        ?: handle.uriOrPath

internal fun resolveArtifactWorkspaceRelativePath(
    handle: ArtifactHandle,
    workspaceRootPath: String,
): String? {
    val host = handle.hostPath?.trim().orEmpty()
    if (host.isNotEmpty() && workspaceRootPath.isNotBlank()) {
        val rootCanonical = runCatching { File(workspaceRootPath).canonicalFile.invariantSeparatorsPath.trimEnd('/') }.getOrNull()
        val hostCanonical = runCatching { File(host).canonicalFile.invariantSeparatorsPath }.getOrNull()
        if (rootCanonical != null && hostCanonical != null && hostCanonical.startsWith("$rootCanonical/")) {
            return hostCanonical.removePrefix("$rootCanonical/")
        }
    }
    val guest = handle.guestPath?.trim().orEmpty()
    if (guest.startsWith("/workspace/")) {
        return guest.removePrefix("/workspace/").trimStart('/').takeIf(String::isNotBlank)
    }
    return null
}

@Composable
internal fun WorkspaceArtifactBusSection(
    onOpenWorkspaceFolder: (String) -> Unit,
    onFeedback: (String, Boolean) -> Unit,
    bus: NexoArtifactBus = NexoArtifactBus.shared,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val revision by bus.observeChanges().collectAsStateWithLifecycle(initialValue = 0L)
    var selectedKind by remember { mutableStateOf<ArtifactHandleKind?>(null) }
    var handles by remember { mutableStateOf<List<ArtifactHandle>>(emptyList()) }
    var inspected by remember { mutableStateOf<ArtifactHandle?>(null) }
    var pendingExportPath by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }

    val workspaceRootPath = remember(appContext) {
        TerminalRuntime.userWorkspacePath.ifBlank {
            TerminalPrivateStorage.workspace(appContext.filesDir).absolutePath
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        val sourcePath = pendingExportPath
        pendingExportPath = null
        if (uri != null && !sourcePath.isNullOrBlank()) {
            exporting = true
            scope.launch {
                val err = withContext(Dispatchers.IO) {
                    runCatching { copyLocalArtifactToUri(appContext, File(sourcePath), uri) }.exceptionOrNull()
                }
                exporting = false
                if (err == null) {
                    onFeedback("已从跨运行时总线导出文件", false)
                } else {
                    onFeedback("导出失败：${err.message ?: "无法读取源文件"}", true)
                }
            }
        }
    }

    LaunchedEffect(revision, selectedKind) {
        handles = withContext(Dispatchers.IO) {
            bus.list(ArtifactFilter(kind = selectedKind, limit = 24))
        }
    }

    val filterOptions: List<Pair<ArtifactHandleKind?, String>> = remember {
        listOf(
            null to "全部",
            ArtifactHandleKind.WORKSPACE_FILE to "Ubuntu",
            ArtifactHandleKind.ANDROID_ATTACHMENT to "Android",
            ArtifactHandleKind.BROWSER_TAB to "浏览器",
            ArtifactHandleKind.PLUGIN_PAGE to "插件 2.0",
            ArtifactHandleKind.LOCAL_PORT to "端口",
        )
    }

    NexoSettingsSectionTitle("跨运行时文件总线")
    NexoSettingsGroup {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                filterOptions.forEach { (kind, label) ->
                    NexoCompactAction(
                        text = label,
                        selected = selectedKind == kind,
                        onClick = { selectedKind = kind },
                    )
                }
            }
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            if (handles.isEmpty()) {
                Text(
                    text = "暂无跨运行时对象",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                )
            } else {
                handles.take(12).forEach { handle ->
                    val sizeText = handle.sizeBytes?.let { Formatter.formatShortFileSize(context, it) }
                    val targetPreview = handle.guestPath ?: handle.hostPath ?: handle.uriOrPath
                    val summaryLine = listOfNotNull(sizeText, targetPreview).joinToString(" · ")
                    ArrowPreference(
                        title = handle.label,
                        summary = summaryLine,
                        endActions = {
                            NexoStatusPill(
                                text = artifactBusKindLabel(handle.kind),
                                tone = artifactBusKindTone(handle.kind),
                            )
                        },
                        onClick = { inspected = handle },
                    )
                }
            }
        }
    }

    inspected?.let { handle ->
        ArtifactBusInspectDialog(
            handle = handle,
            workspaceRootPath = workspaceRootPath,
            bus = bus,
            exporting = exporting,
            onDismiss = { inspected = null },
            onCopyPath = { text ->
                scope.launch {
                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(handle.label, text)))
                    onFeedback("已复制：$text", false)
                }
            },
            onOpenWorkspaceFolder = { folder ->
                inspected = null
                onOpenWorkspaceFolder(folder)
            },
            onExportFile = { file ->
                inspected = null
                pendingExportPath = file.absolutePath
                exportLauncher.launch(file.name)
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArtifactBusInspectDialog(
    handle: ArtifactHandle,
    workspaceRootPath: String,
    bus: NexoArtifactBus,
    exporting: Boolean,
    onDismiss: () -> Unit,
    onCopyPath: (String) -> Unit,
    onOpenWorkspaceFolder: (String) -> Unit,
    onExportFile: (File) -> Unit,
) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val copyTarget = remember(handle) { artifactBusCopyableTarget(handle) }
    val workspaceRelative = remember(handle, workspaceRootPath) {
        resolveArtifactWorkspaceRelativePath(handle, workspaceRootPath)
    }
    val localFile = remember(handle.hostPath) {
        handle.hostPath?.takeIf(String::isNotBlank)?.let(::File)?.takeIf { it.isFile && it.canRead() }
    }
    val routeToWorkspace = remember(handle.id) {
        bus.resolveForTarget(handle.id, ArtifactHandleKind.WORKSPACE_FILE)
    }

    NexoWindowDialog(
        show = true,
        title = handle.label,
        summary = "${artifactBusKindLabel(handle.kind)} · ${handle.id}",
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 460.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ArtifactDetailLine("URI / 路径", handle.uriOrPath)
            handle.hostPath?.let { ArtifactDetailLine("Android 宿主路径", it) }
            handle.guestPath?.let { ArtifactDetailLine("Ubuntu 路径", it) }
            handle.mimeType?.let { ArtifactDetailLine("MIME 类型", it) }
            handle.sizeBytes?.let { ArtifactDetailLine("大小", Formatter.formatShortFileSize(context, it)) }
            ArtifactDetailLine("首选检查策略", handle.preferredInspection.wireValue)
            routeToWorkspace?.let { route ->
                ArtifactDetailLine(
                    "跨运行时路由",
                    "${if (route.zeroCopy) "零拷贝" else "需复制"} · ${route.actionHint}",
                )
            }

            NexoHairlineDivider()

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NexoCompactAction(
                    text = "复制路径",
                    icon = NexoIcons.ContentCopy,
                    onClick = { onCopyPath(copyTarget) },
                )
                if (workspaceRelative != null) {
                    val parentFolder = workspaceRelative.substringBeforeLast('/', "")
                    NexoCompactAction(
                        text = "定位所在目录",
                        icon = NexoIcons.FolderOpen,
                        onClick = { onOpenWorkspaceFolder(parentFolder) },
                    )
                }
                if (localFile != null) {
                    NexoCompactAction(
                        text = "导出文件",
                        icon = NexoIcons.FileDownload,
                        enabled = !exporting,
                        onClick = { onExportFile(localFile) },
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                NexoTextButton(
                    text = "关闭",
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    onClick = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun ArtifactDetailLine(label: String, value: String) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        NexoSingleLineText(
            text = label,
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Text(
            text = value,
            style = MiuixTheme.textStyles.footnote1.copy(fontFamily = NexoMonospace),
            color = MiuixTheme.colorScheme.onSurface,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun copyLocalArtifactToUri(context: Context, source: File, destination: Uri) {
    if (!source.isFile || !source.canRead()) throw IOException("ARTIFACT_SOURCE_UNAVAILABLE")
    context.contentResolver.openOutputStream(destination)?.use { out ->
        source.inputStream().use { input -> input.copyTo(out) }
    } ?: throw IOException("ARTIFACT_EXPORT_STREAM_UNAVAILABLE")
}
