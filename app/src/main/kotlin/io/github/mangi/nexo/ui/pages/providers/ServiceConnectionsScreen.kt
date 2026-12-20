package io.github.mangi.nexo.ui.pages.providers

import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.data.repository.ServiceConnection
import io.github.mangi.nexo.data.repository.ServiceConnectionsRepository
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.screens.capability.CredentialVaultScreen
import io.github.mangi.nexo.ui.voice.SpeechField
import io.github.mangi.nexo.ui.voice.SpeechFieldColumn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ServiceConnectionsScreen(section: String, onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var showVault by rememberSaveable { mutableStateOf(false) }
    var vaultCount by remember { mutableIntStateOf(0) }
    if (showVault) {
        CredentialVaultScreen(onBack = { showVault = false })
        return
    }
    LaunchedEffect(showVault) {
        vaultCount = runCatching {
            withContext(Dispatchers.IO) { CredentialVaultRepository(context).count() }
        }.getOrDefault(0)
    }
    val categories = remember { ServiceConnection.entries.groupBy { it.category } }
    var selected by remember { mutableStateOf(if (section == "OSS") ServiceConnection.OSS else categories[section]?.firstOrNull() ?: ServiceConnection.WEB_SEARCH) }
    val choices = categories.getValue(selected.category)
    var revision by remember { mutableStateOf(0) }
    var baseline by remember(selected, revision) { mutableStateOf<List<String>?>(null) }
    var draft by remember(selected, revision) { mutableStateOf<List<String>>(emptyList()) }
    var message by remember(selected, revision) { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val dirty = baseline != null && baseline != draft
    LaunchedEffect(selected, revision) {
        try {
            ServiceConnectionsRepository.values(context, selected).let { baseline = it; draft = it }
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { message = "无法读取原有凭据，未覆盖任何内容。" }
    }
    fun leave() {
        if (saving) return
        if (dirty) { draft = baseline.orEmpty(); message = "已放弃未保存的修改，再返回一次即可离开。" }
        else onBack()
    }
    EntryBackHandler(enabled = dirty || saving) { leave() }
    MiuixScaffoldPage(title = "服务账户与凭据", onBack = ::leave, modifier = Modifier.imePadding()) {
        item(key = "credential_vault") {
            ProviderSection(title = "统一凭证保险箱") {
                DetailListRow(
                    title = "网页会话与统一凭证",
                    subtitle = "管理网页登录 Cookie、账号密码与 API 令牌，供所有连接按域名复用",
                    icon = NexoIcons.Lock,
                    tone = NexoIconTone.MODEL,
                    value = if (vaultCount > 0) "$vaultCount 项" else "管理",
                    onClick = { showVault = true },
                )
            }
        }
        item(key = "switch") {
            ProviderSection(title = "独立服务连接") {
                Text(
                    text = "模型提供商已有的 Key 无需重复填写；这里仅维护独立第三方服务凭据。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
                val groups = categories.keys.toList()
                NexoSettingsDropdownPreference(title = "服务分类", items = groups, selectedIndex = groups.indexOf(selected.category),
                    enabled = !saving && !dirty, onSelectedIndexChange = { index -> selected = categories.getValue(groups[index]).first() })
                NexoSettingsDropdownPreference(title = "连接", items = choices.map { it.title }, selectedIndex = choices.indexOf(selected),
                    enabled = !saving && !dirty, onSelectedIndexChange = { index -> selected = choices[index] })
            }
        }
        item(key = "edit") {
            ProviderSection(title = selected.title) {
                SpeechFieldColumn {
                    if (baseline == null && message == null) Text("正在读取凭据…")
                    selected.labels.forEachIndexed { index, label ->
                        if (baseline != null && index < draft.size) SpeechField(label, draft[index], secret = true,
                            enabled = !saving, credentialEditor = true, onChange = { value ->
                                draft = draft.toMutableList().apply { set(index, value) }
                            })
                    }
                    message?.let { Text(it) }
                    if (baseline == null && message != null) NexoTextButton(text = "重新读取", onClick = { revision++ })
                    if (dirty) {
                        NexoTextButton(text = if (saving) "正在保存" else "保存凭据", enabled = !saving,
                            onClick = {
                                val before = baseline ?: return@NexoTextButton
                                val values = draft
                                val connection = selected
                                saving = true
                                scope.launch {
                                    try {
                                        ServiceConnectionsRepository.save(context, connection, values, before)
                                        baseline = values.map(String::trim)
                                        draft = baseline.orEmpty()
                                        message = "已保存。"
                                    } catch (error: CancellationException) { throw error }
                                    catch (_: Exception) { message = "保存失败。请填齐这一组字段（或全部留空清除），并确认连接没有在别处修改。" }
                                    finally { saving = false }
                                }
                            })
                        NexoTextButton(text = "撤销未保存的修改", enabled = !saving, onClick = { draft = baseline.orEmpty() })
                    }
                }
            }
        }
    }
}
