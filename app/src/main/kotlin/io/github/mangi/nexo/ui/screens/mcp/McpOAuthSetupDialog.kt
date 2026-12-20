package io.github.mangi.nexo.ui.screens.mcp

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.mcp.McpConnectorAuthorization
import io.github.mangi.nexo.agent.mcp.McpOAuthAndroidFlow
import io.github.mangi.nexo.agent.mcp.McpOAuthAndroidPhase
import io.github.mangi.nexo.agent.browser.AuthorizationCoordinator
import io.github.mangi.nexo.agent.mcp.restoredMcpDialogStatus
import io.github.mangi.nexo.agent.mcp.McpOAuthError
import io.github.mangi.nexo.agent.mcp.McpOAuthException
import io.github.mangi.nexo.agent.mcp.NEXO_MCP_OAUTH_REDIRECT_URI
import io.github.mangi.nexo.agent.mcp.McpServerManager
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.repository.McpServerRepository
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoFieldCaption
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun McpOAuthSetupDialog(
    server: McpServerSetting,
    automatic: Boolean,
    launchOnOpen: Boolean,
    onAutomaticLaunch: () -> Unit,
    onEnterPersonalToken: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by McpOAuthAndroidFlow.status.collectAsStateWithLifecycle()
    val officialPage = McpConnectorAuthorization.officialCredentialPage(server)
    var attemptId by rememberSaveable(server.id) { mutableStateOf<String?>(null) }
    val ownedStatus = status.takeIf { it.belongsTo(server.id, attemptId) }
    val phase = ownedStatus?.phase
    var launching by remember(server.id) { mutableStateOf(false) }
    var restoring by remember(server.id) { mutableStateOf(true) }
    var canAutoLaunch by remember(server.id) { mutableStateOf(false) }
    val active = restoring || launching || (ownedStatus?.isActive == true)
    var issuer by remember(server.id) { mutableStateOf("") }
    var clientId by remember(server.id) { mutableStateOf("") }
    var clientSecret by remember(server.id) { mutableStateOf("") }
    var manual by rememberSaveable(server.id) { mutableStateOf(false) }
    var dcrRejected by remember(server.id) { mutableStateOf(false) }
    var discovering by remember(server.id) { mutableStateOf(false) }
    var discoveryFailed by remember(server.id) { mutableStateOf(false) }
    val form = manual || (!automatic && officialPage == null)
    var error by remember(server.id) { mutableStateOf<String?>(null) }
    fun close() {
        attemptId?.let { McpOAuthAndroidFlow.cancel(server.id, it) }
        onDismiss()
    }
    suspend fun readyToLaunch(): Boolean {
        val existing = try {
            restoredMcpDialogStatus(server.id, attemptId, { McpOAuthAndroidFlow.status.value }) {
                McpOAuthAndroidFlow.restore(context.applicationContext)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: McpOAuthException) { error = mcpOAuthFailureText(failure.reason); return false }
        catch (_: Exception) { error = mcpOAuthFailureText(McpOAuthError.STORE_UNAVAILABLE); return false }
        if (existing == null) return true
        if (existing.serverId == server.id) attemptId = existing.attemptId
        if (existing.phase == McpOAuthAndroidPhase.FAILED) error = mcpOAuthFailureText(existing.error)
        else if (existing.serverId != server.id) error = mcpOAuthFailureText(McpOAuthError.ATTEMPT_IN_PROGRESS)
        return false
    }
    fun launch(automaticLogin: Boolean, credentialPage: String? = null) {
        if (restoring || launching || ownedStatus?.isActive == true) return
        launching = true
        error = null
        dcrRejected = false
        val id = UUID.randomUUID().toString()
        val enteredIssuer = issuer.trim()
        val enteredId = clientId.trim()
        val enteredSecret = clientSecret.trim().takeIf(String::isNotEmpty)
        scope.launch authorize@{
            try {
                if (!readyToLaunch()) return@authorize
                if (credentialPage != null) {
                    AuthorizationCoordinator.openOAuth(context, credentialPage, preferAppLink = true)
                    return@authorize
                }
                attemptId = id
                val app = context.applicationContext
                val activeServer = McpServerRepository.ensureEnabledServer(server)
                val url = if (automaticLogin) McpOAuthAndroidFlow.beginAutomatic(app, activeServer, id)
                    else McpOAuthAndroidFlow.begin(app, activeServer, enteredIssuer, enteredId, id, enteredSecret)
                val current = McpOAuthAndroidFlow.status.value
                if (current.belongsTo(server.id, id) && current.phase == McpOAuthAndroidPhase.AWAITING_BROWSER) {
                    AuthorizationCoordinator.openOAuth(context, url)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: McpOAuthException) {
                if (automaticLogin && failure.reason in DCR_FALLBACK_ERRORS) {
                    dcrRejected = true
                }
                error = mcpOAuthFailureText(failure.reason)
            } catch (_: Exception) { McpOAuthAndroidFlow.cancel(server.id, id); error = "无法打开系统浏览器" }
            finally { launching = false }
        }
    }
    LaunchedEffect(server.id) {
        canAutoLaunch = readyToLaunch()
        restoring = false
    }
    LaunchedEffect(server.id, launchOnOpen, restoring) {
        if (launchOnOpen && !restoring) {
            onAutomaticLaunch()
            if (canAutoLaunch && !active) launch(true, officialPage)
        }
    }
    LaunchedEffect(attemptId, phase) {
        if (phase == McpOAuthAndroidPhase.CONNECTED) {
            discovering = true
            try {
                McpServerManager.refresh(server.id)
                onDismiss()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { discoveryFailed = true }
            finally { discovering = false }
        }
    }
    NexoWindowDialog(show = true, title = server.name, summary = null, onDismissRequest = ::close) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (form) {
                NexoTextField(issuer, { issuer = it.take(4096) }, label = "授权服务 Issuer",
                    supportingText = "需使用 HTTPS 地址（授权服务器根地址）", singleLine = true, enabled = !active, modifier = Modifier.fillMaxWidth())
                NexoTextField(clientId, { clientId = it.take(1024) }, label = "Client ID", singleLine = true,
                    enabled = !active, modifier = Modifier.fillMaxWidth())
                NexoTextField(clientSecret, { clientSecret = it.take(4096) }, label = "Client Secret（可选）",
                    singleLine = true, enabled = !active, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
                NexoFieldCaption("回调地址：$NEXO_MCP_OAUTH_REDIRECT_URI")
            }
            val message = error ?: when {
                discovering -> "正在读取服务工具…"
                discoveryFailed -> "已授权，但未能读取工具。可回到详情重试。"
                phase == McpOAuthAndroidPhase.DISCOVERING -> "正在连接授权服务…"
                phase == McpOAuthAndroidPhase.AWAITING_BROWSER -> "请在浏览器完成授权后返回"
                phase == McpOAuthAndroidPhase.EXCHANGING -> "正在验证授权…"
                phase == McpOAuthAndroidPhase.FAILED -> mcpOAuthFailureText(ownedStatus?.error)
                else -> null
            }
            if (message != null) Text(message, style = MiuixTheme.textStyles.body2)
            if (dcrRejected && !form && !active && !discovering && !discoveryFailed) {
                NexoFieldCaption("部分国内或企业 OAuth 服务商不支持自动动态注册（DCR），可改用开发者后台申请的 Client ID / Secret 完成授权。")
            }
            if (!form && !active && !discovering && !discoveryFailed) {
                if (officialPage != null) {
                    val altActions = buildList {
                        add(NexoDialogActionSpec("填写官网 MCP Token", onClick = onEnterPersonalToken))
                        if (McpConnectorAuthorization.acceptsOAuthRegistration(server)) {
                            add(NexoDialogActionSpec("使用预注册 OAuth", onClick = { manual = true; error = null }))
                        }
                    }
                    NexoHairlineDivider()
                    NexoEqualButtonRow(altActions, buttonHeight = 40.dp)
                } else if (automatic && message != null) {
                    NexoHairlineDivider()
                    NexoEqualButtonRow(
                        actions = listOf(
                            NexoDialogActionSpec(
                                text = if (dcrRejected) "填写预注册 Client ID / Secret" else "手动配置 OAuth",
                                onClick = { manual = true; error = null },
                                primary = dcrRejected,
                            ),
                        ),
                        buttonHeight = 40.dp,
                    )
                }
            }
        }
        MiuixDialogActions(
            modifier = Modifier.padding(top = 12.dp),
            confirmText = when {
                discoveryFailed -> "返回详情"
                officialPage != null && !form -> "打开腾讯会议官网"
                else -> "打开浏览器"
            },
            confirmEnabled = !active && !discovering && (!form || issuer.isNotBlank() && clientId.isNotBlank() || discoveryFailed),
            onCancel = ::close,
            onConfirm = {
                when {
                    discoveryFailed -> onDismiss()
                    officialPage != null && !form -> launch(false, officialPage)
                    else -> launch(!form)
                }
            },
        )
    }
}

private val DCR_FALLBACK_ERRORS = setOf(
    McpOAuthError.UNSUPPORTED_PROVIDER,
    McpOAuthError.REGISTRATION_REJECTED,
    McpOAuthError.METADATA_UNAVAILABLE,
)

internal fun mcpOAuthFailureText(reason: McpOAuthError?): String = when (reason) {
    McpOAuthError.REAUTHORIZATION_REQUIRED -> "授权已失效或令牌已过期，请重新完成浏览器授权"
    McpOAuthError.TOKEN_REJECTED -> "授权令牌已被服务拒绝，请重新授权"
    McpOAuthError.BINDING_MISMATCH -> "服务地址或授权绑定已变更，请重新授权"
    McpOAuthError.AUTHORIZATION_DENIED -> "授权已拒绝或取消"
    McpOAuthError.EXPIRED_ATTEMPT -> "授权已超时，请重试"
    McpOAuthError.ATTEMPT_IN_PROGRESS -> "另一个授权正在进行"
    McpOAuthError.ISSUER_MISMATCH, McpOAuthError.RESOURCE_MISMATCH -> "授权服务与 MCP 地址不匹配"
    McpOAuthError.UNSUPPORTED_PROVIDER -> "该服务商不支持自动动态注册（DCR），请改用预注册的 Client ID / Secret 连接"
    McpOAuthError.REGISTRATION_REJECTED -> "服务商拒绝了自动客户端注册，请改用预注册的 Client ID / Secret 连接"
    McpOAuthError.RESOURCE_VERIFICATION_FAILED -> "服务未接受此次授权，原连接未变更"
    McpOAuthError.NETWORK, McpOAuthError.METADATA_UNAVAILABLE -> "暂时无法访问授权服务，请重试"
    else -> "授权未完成，请重试"
}
