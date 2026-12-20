package io.github.mangi.nexo.ui.screens.prompt

import io.github.mangi.nexo.agent.prompt.writePromptExportZip
import io.github.mangi.nexo.agent.prompt.writePromptExportText
import io.github.mangi.nexo.agent.prompt.inspectPromptImportUri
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
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.prompt.PromptImportCodec
import io.github.mangi.nexo.agent.prompt.PromptImportPreview
import io.github.mangi.nexo.agent.prompt.PromptImportResult
import io.github.mangi.nexo.agent.prompt.PromptModulePackCodec
import io.github.mangi.nexo.agent.prompt.PromptTemplate
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoWindowBottomSheet
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle

internal class PromptTransferPanelState {
    val status = mutableStateOf<String?>(null)
    val statusError = mutableStateOf(false)
    val pendingImport = mutableStateOf<PromptImportPreview?>(null)
}

@Composable
internal fun PromptTransferPanel(
    store: PromptInjectionUiStore,
    state: PromptTransferPanelState,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    val context = LocalContext.current
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    var status by state.status
    var statusError by state.statusError
    var pendingImport by state.pendingImport
    var showPickSingleExport by remember { mutableStateOf(false) }
    var selectedExportTemplate by remember { mutableStateOf<PromptTemplate?>(null) }

    val importFailed = stringResource(R.string.prompt_injection_import_failed)
    val exportFailed = stringResource(R.string.prompt_injection_export_failed)
    val exportSuccess = stringResource(R.string.prompt_injection_export_success)

    fun report(message: String, error: Boolean = false) {
        status = message
        statusError = error
    }

    val exportJson = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val result = runCatching {
                    val raw = withContext(Dispatchers.IO) { PromptImportCodec.exportNative(store.config) }
                    writePromptExportText(context, uri, raw)
                }
                report(if (result.isSuccess) exportSuccess else exportFailed, result.isFailure)
            }
        }
    }
    val exportZipPack = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val result = runCatching {
                    val bytes = withContext(Dispatchers.IO) {
                        PromptModulePackCodec.exportModulePackZip(store.config.templates)
                    }
                    writePromptExportZip(context, uri, bytes)
                }
                report(if (result.isSuccess) exportSuccess else exportFailed, result.isFailure)
            }
        }
    }
    val importAny = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                when (val result = inspectPromptImportUri(context, uri)) {
                    is PromptImportResult.Success -> pendingImport = result.preview
                    is PromptImportResult.Failure -> report(result.message.ifBlank { importFailed }, true)
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = stringResource(R.string.prompt_injection_transfer_title),
                    style = MiuixTheme.textStyles.body1,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.prompt_injection_transfer_note),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        status?.let { message -> PromptInlineStatus(text = message, isError = statusError) }

        SmallTitle("模型模组包与 GitHub 预设包 (.zip / .json)")
        Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
            ArrowPreference(
                title = "导出多模型模组包 (.zip)",
                summary = "按模型家族分目录打包全部方案（含 manifest.json 与 README）",
                onClick = { exportZipPack.launch("nexo-model-modules-" + fileStamp() + ".zip") },
            )
            ArrowPreference(
                title = "导入模组包 / GitHub 预设包 (.zip)",
                summary = "自动识别 Nexo 模组包、GitHub 多模型目录、酒馆预设与 regex 目录",
                onClick = {
                    importAny.launch(
                        arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"),
                    )
                },
            )
        }

        SmallTitle(stringResource(R.string.prompt_injection_native_json))
        Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
            ArrowPreference(
                title = stringResource(R.string.prompt_injection_export_json),
                summary = stringResource(R.string.prompt_injection_export_json_summary),
                onClick = { exportJson.launch("nexo-prompt-injection-" + fileStamp() + ".json") },
            )
            ArrowPreference(
                title = stringResource(R.string.prompt_injection_import_json),
                summary = stringResource(R.string.prompt_injection_import_json_summary),
                onClick = { importAny.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
            )
        }

        SmallTitle(stringResource(R.string.prompt_injection_text_formats))
        Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
            ArrowPreference(
                title = stringResource(R.string.prompt_injection_import_md),
                summary = stringResource(R.string.prompt_injection_import_md_summary),
                onClick = { importAny.launch(arrayOf("text/markdown", "text/plain", "text/*")) },
            )
            ArrowPreference(
                title = stringResource(R.string.prompt_injection_import_txt),
                summary = stringResource(R.string.prompt_injection_import_txt_summary),
                onClick = { importAny.launch(arrayOf("text/plain", "text/*")) },
            )
            ArrowPreference(
                title = stringResource(R.string.prompt_injection_export_template),
                summary = stringResource(R.string.prompt_injection_export_template_summary),
                onClick = { showPickSingleExport = true },
            )
        }
        Text(
            text = stringResource(R.string.prompt_injection_template_export_note),
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
        )
    }

    if (showPickSingleExport) {
        val templates = store.config.templates.sortedBy { it.name.lowercase() }
        NexoWindowBottomSheet(
            show = true,
            title = stringResource(R.string.prompt_injection_export_template),
            onDismissRequest = { showPickSingleExport = false },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 18.dp),
            ) {
                if (templates.isEmpty()) {
                    PromptEmptyState(
                        title = stringResource(R.string.prompt_injection_empty_title),
                        summary = stringResource(R.string.prompt_injection_empty_summary),
                        icon = Icons.Rounded.Description,
                    )
                } else {
                    Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
                        templates.forEachIndexed { idx, tpl ->
                            if (idx > 0) NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                            DetailListRow(
                                title = tpl.name.ifBlank { stringResource(R.string.prompt_injection_untitled_template) },
                                subtitle = "${tpl.blocks.size} 条指令 · ${promptCount(tpl.characterCount)} 字符",
                                icon = Icons.Rounded.Layers,
                                tone = NexoIconTone.MODEL,
                                onClick = {
                                    showPickSingleExport = false
                                    selectedExportTemplate = tpl
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    PromptSingleExportSheet(
        template = selectedExportTemplate,
        onDismiss = { selectedExportTemplate = null },
        onResult = { msg, err -> report(msg, err) },
    )

    PromptImportConfirmDialog(
        preview = pendingImport,
        store = store,
        onDismiss = { pendingImport = null },
        onResult = { msg, err -> report(msg, err) },
    )
}

private fun fileStamp(): String =
    SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
