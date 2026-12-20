package io.github.mangi.nexo.ui.screens.capability

import io.github.mangi.nexo.agent.connector.mailConnection
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Mail
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.connector.MailAccountStatus
import io.github.mangi.nexo.agent.connector.MailPreset
import io.github.mangi.nexo.agent.connector.OutlookAuthorizationException
import io.github.mangi.nexo.agent.connector.OutlookDeviceAuthorization
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.DialogChoicePreference
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun MailSetupScreen(preset: MailPreset, onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val isOutlook = preset.id == "outlook_mail"
    val service = remember(context) { mailConnection(context) }
    val scope = rememberCoroutineScope()
    var account by remember(preset.id) { mutableStateOf<MailAccountStatus?>(null) }
    var email by remember(preset.id) { mutableStateOf("") }
    var credential by remember(preset.id) { mutableStateOf("") }
    var login by remember(preset.id) { mutableStateOf(preset.login.first()) }
    var busy by remember(preset.id) { mutableStateOf(true) }
    var message by remember(preset.id) { mutableStateOf<String?>(null) }
    var remove by remember(preset.id) { mutableStateOf(false) }
    val registeredOutlookId = io.github.mangi.nexo.BuildConfig.OUTLOOK_CLIENT_ID
        .takeIf(OutlookDeviceAuthorization::validClientId)
    var outlookClientId by remember(preset.id) { mutableStateOf(registeredOutlookId.orEmpty()) }
    var authorizationJob by remember(preset.id) { mutableStateOf<Job?>(null) }
    var challenge by remember(preset.id) { mutableStateOf<OutlookDeviceAuthorization.Challenge?>(null) }
    fun back() {
        authorizationJob?.let { it.cancel(); return }
        if (!busy) onBack()
    }
    EntryBackHandler(onBack = ::back)
    LaunchedEffect(preset.id) {
        try {
            account = service.account(preset)
            account?.let { email = it.email; login = it.login; outlookClientId = registeredOutlookId ?: it.outlookClientId.orEmpty() }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { message = "无法读取本机凭据，请重新配置" }
        finally { busy = false }
    }
    fun work(failure: String, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: OutlookAuthorizationException) { message = outlookFailure(e) }
            catch (_: Exception) { message = failure }
            finally { busy = false }
        }
    }
    fun authorizeOutlook() {
        if (busy) return
        val address = email.trim()
        val clientId = outlookClientId.trim()
        busy = true
        message = null
        authorizationJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val attempt = service.beginOutlookAuthorization(preset, address, clientId)
                challenge = attempt
                if (!openMailCloudProviderPage(context, attempt.verificationUrl)) {
                    message = "无法打开浏览器，可在其他设备访问授权页"
                }
                service.finishOutlookAuthorization(preset, address, attempt)
                account = service.account(preset)
                message = "授权已保存，IMAP 连接已验证"
            } catch (e: CancellationException) { throw e }
            catch (e: OutlookAuthorizationException) { message = outlookFailure(e) }
            catch (_: IllegalArgumentException) { message = "请检查邮箱地址和应用客户端 ID" }
            catch (_: Exception) { message = "未能保存 Outlook 授权" }
            finally { challenge = null; authorizationJob = null; busy = false }
        }
        authorizationJob?.start()
    }
    MiuixScaffoldPage(title = preset.name, compactTitle = true, onBack = ::back, actions = {
        if (authorizationJob != null) {
            NexoCompactAction("取消", onClick = { authorizationJob?.cancel(); message = null })
        } else if (isOutlook) {
            NexoCompactAction(if (account == null) "设备授权" else "重新授权", selected = true,
                enabled = !busy && email.isNotBlank() && OutlookDeviceAuthorization.validClientId(outlookClientId.trim()),
                onClick = ::authorizeOutlook)
        } else NexoCompactAction("保存", enabled = !busy && email.isNotBlank() && credential.isNotBlank(), selected = true, onClick = {
            work("凭据未保存，请检查邮箱地址和授权信息") {
                service.save(preset, email, login, credential)
                credential = ""
                account = service.account(preset)
                message = "已保存到本机"
            }
        })
    }, overlay = {
        NexoWindowDialog(show = remove, title = "移除此邮箱的凭据？", onDismissRequest = { remove = false }) {
            MiuixDialogActions("移除", destructive = true, onCancel = { remove = false }, onConfirm = {
                remove = false
                work("未能移除凭据") {
                    service.disconnect(preset)
                    account = null
                    email = ""
                    credential = ""
                    outlookClientId = registeredOutlookId.orEmpty()
                    message = "已移除"
                }
            })
        }
    }) {
        item {
            NexoSettingsGroup {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    NexoTextField(email, { email = it.take(254) }, label = "邮箱地址", singleLine = true,
                        enabled = !busy, modifier = Modifier.fillMaxWidth())
                    if (isOutlook && registeredOutlookId == null) {
                        NexoTextField(outlookClientId, { outlookClientId = it.take(64) }, label = "应用客户端 ID",
                            supportingText = "Microsoft Entra 应用客户端 ID", singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
                    } else if (!isOutlook) {
                        if (preset.login.size > 1) DialogChoicePreference("授权方式", login.label, preset.login.map { it.label },
                            preset.login.indexOf(login)) { if (!busy) { login = preset.login[it]; credential = "" } }
                        NexoTextField(credential, { credential = it.take(8_192) }, label = login.label, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(), enabled = !busy, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
        challenge?.let { attempt -> item {
            NexoSettingsGroup {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("仅在 Microsoft 授权页输入代码，确认应用名称和邮箱", style = MiuixTheme.textStyles.body2)
                    SelectionContainer { Text(attempt.userCode, style = MiuixTheme.textStyles.body1) }
                    SelectionContainer { Text(attempt.verificationUrl, style = MiuixTheme.textStyles.body2) }
                    NexoTextButton("打开 Microsoft 授权页", onClick = {
                        message = if (openMailCloudProviderPage(context, attempt.verificationUrl)) null
                            else "无法打开浏览器，可在其他设备访问上方网址"
                    })
                }
            }
        } }
        item {
            NexoSettingsGroup {
                val servers = if (isOutlook) "IMAP ${preset.imap}" else "IMAP ${preset.imap} · SMTP ${preset.smtp}"
                DetailListRow("服务器", servers, Icons.Rounded.Mail)
                DetailListRow(if (isOutlook) "检查 IMAP 连接" else "检查连接", subtitle = if (isOutlook) account?.email else null,
                    icon = Icons.Rounded.Refresh, enabled = !busy && account?.let { !isOutlook || it.outlookClientId != null } == true, onClick = {
                    work(if (isOutlook) "IMAP 连接未通过，请确认邮箱与授权匹配且已启用 IMAP"
                        else "未能连接邮箱。请确认服务已开启、凭据正确且未过期") {
                        val result = service.check(preset)
                        val inbox = "IMAP 已连接 · 收件箱 ${result.inboxCount.coerceAtLeast(0)} 封"
                        message = when (result.outgoingAuthenticated) {
                            true -> "$inbox · SMTP 已授权"
                            false -> "$inbox · SMTP 未通过"
                            null -> inbox
                        }
                    }
                })
                if (account != null) DetailListRow("移除凭据", icon = Icons.Rounded.DeleteOutline,
                    tone = NexoIconTone.RISK, enabled = !busy, onClick = { remove = true })
            }
        }
        if ((busy && challenge == null) || message != null) item {
            Text(message ?: "处理中…", Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                style = MiuixTheme.textStyles.body2)
        }
    }
}

private fun outlookFailure(error: OutlookAuthorizationException): String = when (error.kind) {
    OutlookAuthorizationException.Kind.EXPIRED -> "Outlook 授权已过期，请重新授权"
    OutlookAuthorizationException.Kind.DENIED -> "Microsoft 未授予访问权限，请确认账户和组织策略"
    OutlookAuthorizationException.Kind.REJECTED -> "Microsoft 拒绝授权，请检查应用注册、IMAP 权限和组织策略"
    OutlookAuthorizationException.Kind.RATE_LIMITED -> "Microsoft 请求过于频繁，请稍后重试"
    OutlookAuthorizationException.Kind.NETWORK, OutlookAuthorizationException.Kind.TIMEOUT -> "无法连接 Microsoft 授权服务，请重试"
    OutlookAuthorizationException.Kind.MALFORMED -> "Microsoft 授权响应无法识别，请重试"
}

/** Pass only the provider page URL to the OS, never the code, tokens, or form fields. */
internal fun openMailCloudProviderPage(context: Context, url: String): Boolean {
    val uri = Uri.parse(url)
    if (uri.scheme != "https" || uri.host.isNullOrBlank()) return false
    return try {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

