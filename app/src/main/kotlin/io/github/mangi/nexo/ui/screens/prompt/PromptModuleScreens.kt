package io.github.mangi.nexo.ui.screens.prompt

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.prompt.ModelPatternMatcher
import io.github.mangi.nexo.agent.prompt.PromptBlock
import io.github.mangi.nexo.agent.prompt.PromptImportFormat
import io.github.mangi.nexo.agent.prompt.PromptImportGateway
import io.github.mangi.nexo.agent.prompt.PromptImportNoticeKind
import io.github.mangi.nexo.agent.prompt.PromptImportPreview
import io.github.mangi.nexo.agent.prompt.PromptImportResult
import io.github.mangi.nexo.agent.prompt.PromptInjectionConfig
import io.github.mangi.nexo.agent.prompt.PromptInjectionStore
import io.github.mangi.nexo.agent.prompt.PromptModuleMeta
import io.github.mangi.nexo.agent.prompt.PromptModulePackCodec
import io.github.mangi.nexo.agent.prompt.PromptModuleScaffolds
import io.github.mangi.nexo.agent.prompt.PromptTemplate
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoWindowBottomSheet
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.UUID

/**
 * Unified creation sheet triggered from the Prompt Library TopAppBar `+` button:
 * - Blank template
 * - Per-model preset scaffolds (Claude / Gemini / DeepSeek / GPT / Universal)
 * - Direct file import (JSON / ZIP / Markdown / TXT)
 */
@Composable
internal fun PromptCreateTemplateSheet(
    show: Boolean,
    onDismiss: () -> Unit,
    onCreateTemplate: (PromptTemplate) -> Unit,
    onRequestImportFile: () -> Unit,
) {
    if (!show) return
    NexoWindowBottomSheet(
        show = true,
        title = "新建行为方案",
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 540.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            NexoSettingsCard(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
                DetailListRow(
                    title = "空白行为方案",
                    subtitle = "自定义名称、注入位置与作用范围",
                    icon = Icons.Rounded.Add,
                    tone = NexoIconTone.SYSTEM,
                    onClick = {
                        onDismiss()
                        onCreateTemplate(
                            PromptTemplate(
                                name = "",
                                description = "",
                                blocks = listOf(PromptBlock(title = "", content = "", order = 0)),
                                source = "manual",
                            ),
                        )
                    },
                )
                NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                DetailListRow(
                    title = "从文件导入",
                    subtitle = "支持 Nexo 模组 JSON、GitHub 多模型 ZIP、酒馆预设、MD / TXT",
                    icon = Icons.Rounded.Download,
                    tone = NexoIconTone.TOOL,
                    onClick = {
                        onDismiss()
                        onRequestImportFile()
                    },
                )
            }
            NexoSettingsSmallTitle("按模型预设骨架（自动匹配模型）")
            NexoSettingsCard(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
                PromptModuleScaffolds.ALL.forEachIndexed { index, scaffold ->
                    if (index > 0) NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                    DetailListRow(
                        title = scaffold.title,
                        subtitle = scaffold.subtitle,
                        icon = Icons.Rounded.AutoAwesome,
                        tone = NexoIconTone.MODEL,
                        onClick = {
                            onDismiss()
                            onCreateTemplate(scaffold.build())
                        },
                    )
                }
            }
        }
    }
}

/**
 * Unified single-template export bottom sheet (JSON module / Markdown / Plain Text).
 * Replaces the legacy full-page `PromptExportPickerScreen`.
 */
@Composable
internal fun PromptSingleExportSheet(
    template: PromptTemplate?,
    onDismiss: () -> Unit,
    onResult: (message: String, isError: Boolean) -> Unit,
) {
    if (template == null) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val exportSuccess = stringResource(R.string.prompt_injection_export_success)
    val exportFailed = stringResource(R.string.prompt_injection_export_failed)
    var activeTemplate by remember(template.id) { mutableStateOf(template) }
    val safeName = remember(template.name) {
        template.name.trim()
            .ifBlank { "prompt-template" }
            .replace(Regex("[\\\\/:*?\"<>|\\s]+"), "-")
            .take(64)
    }

    val jsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val res = runCatching {
                    val raw = withContext(Dispatchers.IO) { PromptModulePackCodec.exportModuleJson(activeTemplate) }
                    writePromptExportText(context, uri, raw)
                }
                onResult(
                    if (res.isSuccess) "已导出模组 JSON：${activeTemplate.name.ifBlank { "未命名方案" }}" else exportFailed,
                    res.isFailure,
                )
                onDismiss()
            }
        }
    }
    val mdLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val res = runCatching {
                    writePromptExportText(context, uri, PromptInjectionTextCodec.exportMarkdown(activeTemplate))
                }
                onResult(if (res.isSuccess) exportSuccess else exportFailed, res.isFailure)
                onDismiss()
            }
        }
    }
    val txtLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val res = runCatching {
                    writePromptExportText(context, uri, PromptInjectionTextCodec.exportText(activeTemplate))
                }
                onResult(if (res.isSuccess) exportSuccess else exportFailed, res.isFailure)
                onDismiss()
            }
        }
    }

    NexoWindowBottomSheet(
        show = true,
        title = "导出「${template.name.ifBlank { "未命名方案" }}」",
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NexoSettingsCard(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
                DetailListRow(
                    title = "导出模型模组 (.json)",
                    subtitle = "完整保留模型匹配规则、协议兼容、正则管线与所有指令块",
                    icon = Icons.Rounded.Upload,
                    tone = NexoIconTone.MODEL,
                    onClick = {
                        activeTemplate = template
                        jsonLauncher.launch("nexo-module-$safeName.json")
                    },
                )
                NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                DetailListRow(
                    title = stringResource(R.string.prompt_injection_export_md),
                    subtitle = "人类可读文档格式，适合版本管理与文本分享",
                    icon = Icons.Rounded.Description,
                    tone = NexoIconTone.DATA,
                    onClick = {
                        activeTemplate = template
                        mdLauncher.launch("$safeName.md")
                    },
                )
                NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                DetailListRow(
                    title = stringResource(R.string.prompt_injection_export_txt),
                    subtitle = "纯文本导出，适合直接复制粘贴",
                    icon = Icons.Rounded.Description,
                    tone = NexoIconTone.SYSTEM,
                    onClick = {
                        activeTemplate = template
                        txtLauncher.launch("$safeName.txt")
                    },
                )
            }
        }
    }
}

/**
 * Single unified import confirmation dialog shared across Library quick import and Transfer Tab.
 */
@Composable
internal fun PromptImportConfirmDialog(
    preview: PromptImportPreview?,
    store: PromptInjectionUiStore,
    onDismiss: () -> Unit,
    onResult: (message: String, isError: Boolean) -> Unit,
) {
    if (preview == null) return
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val fallbackName = stringResource(R.string.prompt_injection_untitled_template)
    val importFailed = stringResource(R.string.prompt_injection_import_failed)
    val nativeRestore = preview.format == PromptImportFormat.NEXO_NATIVE
    val incoming = PromptInjectionConfig(
        templates = preview.templates,
        bindings = if (nativeRestore) preview.bindings else emptyList(),
    )
    val summary = if (nativeRestore) {
        stringResource(
            R.string.prompt_injection_import_native_confirm,
            store.config.templates.size,
            store.config.bindings.size,
            incoming.templates.size,
            incoming.bindings.size,
        )
    } else {
        stringResource(R.string.prompt_injection_import_external_confirm, incoming.templates.size)
    }

    NexoWindowDialog(
        show = true,
        title = stringResource(R.string.prompt_injection_import_confirm_title),
        summary = summary,
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = promptImportFormatLabel(preview.format),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = preview.name.ifBlank { fallbackName },
                style = MiuixTheme.textStyles.body1,
                fontWeight = FontWeight.Medium,
            )
            if (preview.description.isNotBlank()) {
                Text(
                    text = preview.description,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Text(
                text = stringResource(
                    R.string.prompt_injection_import_preview_counts,
                    preview.templates.size,
                    preview.blockCount,
                    preview.characterCount,
                ),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            preview.templates.take(12).forEach { tpl ->
                val familyTag = tpl.module.family.takeIf(String::isNotBlank)?.let {
                    " · ${ModelPatternMatcher.familyLabel(it)}"
                }.orEmpty()
                val regexTag = if (tpl.module.regexRules.isNotEmpty()) " · ${tpl.module.regexRules.size} 正则" else ""
                Text(
                    text = "• ${tpl.name.ifBlank { fallbackName }}（${tpl.blocks.size} 块$familyTag$regexTag）",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            if (preview.templates.size > 12) {
                Text(
                    text = "…以及其余 ${preview.templates.size - 12} 个方案",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Text(
                text = stringResource(
                    R.string.prompt_injection_import_source,
                    preview.sourceBytes,
                    preview.sourceSha256,
                ),
                style = MiuixTheme.textStyles.footnote2.copy(fontFamily = FontFamily.Monospace),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Text(
                text = stringResource(
                    if (nativeRestore) R.string.prompt_injection_import_native_warning
                    else R.string.prompt_injection_import_external_warning,
                ),
                style = MiuixTheme.textStyles.footnote1,
                color = if (nativeRestore) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            if (preview.notices.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.prompt_injection_import_notices),
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = FontWeight.Medium,
                )
                preview.notices.take(8).forEach { notice ->
                    Text(
                        text = "• ${notice.message}",
                        style = MiuixTheme.textStyles.footnote2,
                        color = if (notice.kind == PromptImportNoticeKind.UNTRUSTED_TOOL_DECLARATION) {
                            MiuixTheme.colorScheme.error
                        } else {
                            MiuixTheme.colorScheme.onSurfaceVariantSummary
                        },
                    )
                }
            }
        }
        MiuixDialogActions(
            confirmText = stringResource(
                if (nativeRestore) R.string.prompt_injection_restore_action
                else R.string.prompt_injection_import_action,
            ),
            onCancel = onDismiss,
            onConfirm = {
                onDismiss()
                scope.launch {
                    val added = if (nativeRestore) {
                        if (store.replaceConfig(incoming)) incoming.templates.size else null
                    } else {
                        appendImportedTemplates(store, preview, fallbackName)
                    }
                    onResult(
                        if (added != null) {
                            resources.getString(R.string.prompt_injection_import_success, added)
                        } else {
                            importFailed
                        },
                        added == null,
                    )
                }
            },
        )
    }
}

internal suspend fun inspectPromptImportUri(context: Context, uri: Uri): PromptImportResult =
    withContext(Dispatchers.IO) {
        try {
            PromptImportGateway.inspectUri(context.contentResolver, uri)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            PromptImportResult.Failure(
                code = io.github.mangi.nexo.agent.prompt.PromptImportErrorCode.READ_FAILED,
                message = failure.message.orEmpty(),
            )
        }
    }

internal suspend fun appendImportedTemplates(
    store: PromptInjectionUiStore,
    preview: PromptImportPreview,
    fallbackName: String,
): Int? {
    if (preview.templates.isEmpty()) return null
    val current = store.config.templates
    if (current.size + preview.templates.size > PromptInjectionStore.MAX_TEMPLATES) return null
    val usedNames = current.mapTo(hashSetOf(), PromptTemplate::name)
    val now = System.currentTimeMillis()
    val imported = preview.templates.map { template ->
        val name = uniquePromptImportedName(template.name, usedNames, fallbackName)
        usedNames += name
        template.copy(
            id = UUID.randomUUID().toString(),
            name = name,
            createdAt = now,
            updatedAt = now,
            source = template.source.ifBlank { "import" },
        )
    }
    val saved = store.replaceConfig(store.config.copy(templates = current + imported))
    return if (saved) imported.size else null
}

private fun uniquePromptImportedName(
    name: String,
    used: Set<String>,
    fallbackName: String,
): String {
    val base = name.trim()
        .ifBlank { fallbackName }
        .take(PromptInjectionStore.MAX_TEMPLATE_NAME_CHARS)
    if (base !in used) return base
    var index = 2
    while (true) {
        val suffix = " ($index)"
        val stem = base.take((PromptInjectionStore.MAX_TEMPLATE_NAME_CHARS - suffix.length).coerceAtLeast(1))
        val candidate = stem + suffix
        if (candidate !in used) return candidate
        index += 1
    }
}

@Composable
internal fun promptImportFormatLabel(format: PromptImportFormat): String = when (format) {
    PromptImportFormat.NEXO_MODULE -> "Nexo 模型模组 / 模组包"
    else -> stringResource(
        when (format) {
            PromptImportFormat.NEXO_NATIVE -> R.string.prompt_injection_format_native
            PromptImportFormat.PRO_PRESET -> R.string.prompt_injection_format_pro
            PromptImportFormat.SILLYTAVERN_PRESET -> R.string.prompt_injection_format_sillytavern
            PromptImportFormat.GENERIC_JSON -> R.string.prompt_injection_format_json
            PromptImportFormat.MARKDOWN -> R.string.prompt_injection_format_markdown
            PromptImportFormat.PLAIN_TEXT -> R.string.prompt_injection_format_text
            PromptImportFormat.CHARACTER_CARD_PNG -> R.string.prompt_injection_format_character_card
            PromptImportFormat.NEXO_MODULE -> R.string.prompt_injection_format_native
        },
    )
}

internal suspend fun writePromptExportText(context: Context, uri: Uri, text: String) = withContext(Dispatchers.IO) {
    val output = context.contentResolver.openOutputStream(uri, "wt")
        ?: throw IllegalStateException("Cannot open output")
    output.bufferedWriter(Charsets.UTF_8).use { writer -> writer.write(text) }
}
