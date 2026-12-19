package io.github.mangi.nexo.ui.screens.mcp

import io.github.mangi.nexo.agent.mcp.ConnectorCatalogEntry
import io.github.mangi.nexo.agent.mcp.mcpWorkshop
import io.github.mangi.nexo.agent.mcp.StdioPreset
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoFieldCaption
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun StdioSetupDialog(entry: ConnectorCatalogEntry, onDismiss: () -> Unit, onSaved: (String) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var preset by remember(entry.id) { mutableStateOf<StdioPreset?>(null) }
    val target = "debian"
    var linuxBackend by remember(entry.id) { mutableStateOf("proot") }
    var offlineOnly by remember(entry.id) { mutableStateOf(false) }
    var projectId by remember(entry.id) { mutableStateOf("") }
    var connectionString by remember(entry.id) { mutableStateOf("") }
    var error by remember(entry.id) { mutableStateOf<String?>(null) }
    var saving by remember(entry.id) { mutableStateOf(false) }
    val fields = remember(entry.id) { mutableStateMapOf<String, String>() }
    LaunchedEffect(entry.id) {
        try {
            val existing = mcpWorkshop.installedStdio(entry.id)
            if (existing != null) { onSaved(existing.id); return@LaunchedEffect }
            val (loaded, activeBackend) = mcpWorkshop.loadStdio(context, entry.id)
            linuxBackend = activeBackend
            if (loaded.needsConnectionString && connectionString.isBlank()) {
                connectionString = loaded.defaultConnectionString
            }
            preset = loaded
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "无法读取本地连接配置" }
    }
    NexoWindowDialog(show = true, title = entry.name, onDismissRequest = { if (!saving) onDismiss() }) {
        val recipe = preset
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (recipe != null) {
                if (entry.id == "playwright") {
                    Text("使用 ${mcpExecutionLabel(target, linuxBackend)} 中的 Playwright 环境。",
                        style = MiuixTheme.textStyles.body2)
                } else {
                    val runner = if (recipe.runner == "npx") "Node.js / npm" else "Python / uv"
                    Text("在 ${mcpExecutionLabel(target, linuxBackend)} 中运行（需已安装 $runner）。首次运行将按需拉取软件包，也可开启仅离线缓存模式。",
                        style = MiuixTheme.textStyles.body2)
                    val previewArgs = runCatching {
                        recipe.resolvedArguments(projectId, connectionString, offlineOnly)
                    }.getOrElse { recipe.arguments }
                    NexoFieldCaption((listOf(recipe.runner) + previewArgs).joinToString(" "))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("chroot" to "Root", "proot" to "PRoot").forEach { (value, label) ->
                        val selected = linuxBackend == value
                        NexoCompactAction(
                            text = label,
                            selected = selected,
                            icon = if (selected) Icons.Rounded.Check else null,
                            enabled = !saving,
                            onClick = { linuxBackend = value },
                        )
                    }
                }
                if (entry.id != "playwright") {
                    NexoSettingsCard(Modifier.fillMaxWidth()) {
                        NexoSettingsSwitchPreference(
                            title = "仅离线缓存模式",
                            summary = if (offlineOnly) "仅使用 Linux 本地缓存，禁止联网拉取软件包" else "默认关闭：首次运行允许联网拉取 MCP 软件包",
                            checked = offlineOnly,
                            onCheckedChange = { if (!saving) offlineOnly = it },
                        )
                    }
                }
                if (recipe.needsProjectId) NexoTextField(projectId, { projectId = it.take(80) }, label = "项目 ID",
                    enabled = !saving, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (recipe.needsConnectionString) NexoTextField(
                    value = connectionString,
                    onValueChange = { connectionString = it.take(2048) },
                    label = "MongoDB 连接字符串",
                    supportingText = "支持 mongodb:// 或 mongodb+srv:// 地址",
                    enabled = !saving,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                recipe.environmentNames.forEach { name ->
                    val default = recipe.defaults[name]
                    NexoTextField(fields[name] ?: default.orEmpty(), { fields[name] = it.take(8192) },
                        label = if (name in recipe.optional) "$name（可选）" else name, enabled = !saving,
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        visualTransformation = if (default == null) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                        keyboardOptions = KeyboardOptions(keyboardType = if (default == null) KeyboardType.Password else KeyboardType.Ascii))
                }
            }
            error?.let { Text(it, color = MiuixTheme.colorScheme.error) }
        }
        val connectionValid = recipe == null || !recipe.needsConnectionString ||
            StdioPreset.isValidMongoConnectionString(connectionString)
        MiuixDialogActions(
            modifier = Modifier.padding(top = 12.dp),
            confirmText = "添加",
            cancelEnabled = !saving,
            confirmEnabled = recipe != null && !saving && recipe.required.all { !fields[it].isNullOrBlank() } &&
                (!recipe.needsProjectId || projectId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) && connectionValid,
            onCancel = onDismiss,
            onConfirm = {
                if (recipe != null) {
                    val draft = recipe.draft(
                        entry = entry,
                        target = target,
                        projectId = projectId,
                        linuxBackend = linuxBackend,
                        offlineOnly = offlineOnly,
                        connectionString = connectionString,
                    )
                    val credential = recipe.credential(fields)
                    saving = true
                    scope.launch {
                        try {
                            val saved = mcpWorkshop.installStdio(entry.id, draft, credential)
                            onSaved(saved.id)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { error = "无法保存连接，请检查配置" }
                        finally { saving = false }
                    }
                }
            },
        )
    }
}

