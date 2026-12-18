package io.github.mangi.nexo.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.application.diagnostics.RecentRunReport
import io.github.mangi.nexo.ui.components.*
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun RecentRunReportScreen(onBack: () -> Unit) {
    EntryBackHandler(onBack = onBack)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var generation by rememberSaveable { mutableIntStateOf(0) }
    var report by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    LaunchedEffect(generation) {
        report = null
        report = RecentRunReport.collect(context)
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            saving = true
            scope.launch {
                try {
                    RecentRunReport.export(context, uri, report ?: RecentRunReport.collect(context))
                    Toast.makeText(context, R.string.recent_logs_exported, Toast.LENGTH_SHORT).show()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    Toast.makeText(context, R.string.recent_logs_failed, Toast.LENGTH_LONG).show()
                } finally {
                    saving = false
                }
            }
        }
    }
    val sections = remember(report) { report?.trim()?.split("\n\n").orEmpty() }
    MiuixScaffoldPage(
        title = stringResource(R.string.about_recent_logs),
        onBack = onBack,
        actions = {
            NexoIconButton(onClick = { generation++ }, enabled = report != null && !saving) {
                Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.recent_logs_refresh))
            }
        },
    ) {
        item(key = "export") {
            NexoSettingsGroup {
                NexoSettingsArrowPreference(
                    title = stringResource(R.string.recent_logs_export),
                    summary = stringResource(if (report == null) R.string.recent_logs_loading else R.string.recent_logs_range),
                    enabled = report != null && !saving,
                    startAction = { NexoIconTile(Icons.Rounded.FileDownload, tone = NexoIconTone.TOOL) },
                    onClick = { save.launch("Nexo-Doctor-${java.time.LocalDate.now()}.txt") },
                )
            }
        }
        itemsIndexed(sections, key = { index, _ -> "report-$index" }) { index, section ->
            if (index > 0) NexoSettingsSectionTitle(section.substringBefore('\n'))
            SelectionContainer {
                Text(
                    text = if (index == 0) section.lineSequence().take(2).joinToString("\n") else section.substringAfter('\n', ""),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MiuixTheme.textStyles.footnote1.copy(fontFamily = FontFamily.Monospace),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}
