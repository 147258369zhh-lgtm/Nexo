package io.github.mangi.nexo.ui.components

import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import io.github.mangi.nexo.BuildConfig
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.data.repository.CredentialVaultEntry
import io.github.mangi.nexo.fork.projects.ProjectRepository
import io.github.mangi.nexo.ui.screens.browser.AgentBrowserActivity
import io.github.zhh_lgtm.nexo.ui.chat.GitHubLoginDialog
import kotlinx.coroutines.*

@Composable
internal fun GitHubLoginHost(
    projectId: String?,
    onDismiss: () -> Unit,
    onSaved: (CredentialVaultEntry) -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val service = remember(context) { GitHubLoginService(context) }
    var accounts by remember(projectId) { mutableStateOf(emptyList<CredentialVaultEntry>()) }
    var device by remember { mutableStateOf<GitHubDeviceCode?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(projectId) {
        if (projectId != null) try {
            accounts = withContext(Dispatchers.IO) { ProjectGitAccounts.available(context) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "无法读取已存账号" }
    }
    fun open(url: String) {
        try { context.startActivity(AgentBrowserActivity.createIntent(context, "github-login", url)) }
        catch (_: Exception) { error = "无法打开内置浏览器" }
    }
    fun submit(action: suspend () -> CredentialVaultEntry?) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val entry = action()
                ensureActive()
                if (entry != null) onSaved(entry)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = "验证或绑定失败，请检查令牌权限、网络和保险箱状态" }
            finally { busy = false; device = null }
        }
    }
    val authorize: () -> Unit = {
        submit {
            val code = service.startDeviceFlow()
            device = code
            val deadline = SystemClock.elapsedRealtime() + code.expiresIn * 1000L
            var interval = code.interval.coerceAtLeast(1) * 1000L
            while (SystemClock.elapsedRealtime() + interval < deadline) {
                delay(interval)
                if (SystemClock.elapsedRealtime() >= deadline) break
                when (val result = service.pollDeviceFlow(code.deviceCode, projectId)) {
                    is GitHubDevicePoll.Complete -> return@submit result.entry
                    GitHubDevicePoll.SlowDown -> interval += 5000
                    GitHubDevicePoll.Pending -> Unit
                    GitHubDevicePoll.Expired -> break
                    GitHubDevicePoll.Denied -> { error = "GitHub 授权已拒绝"; return@submit null }
                }
            }
            error = "设备码已过期，请重新授权"
            null
        }
    }
    GitHubLoginDialog(accounts.map { it.id to it.label }, busy, device?.userCode, error,
        onAccount = { id -> submit {
            val entry = accounts.single { it.id == id }
            ProjectRepository.bindGithubAccount(context, checkNotNull(projectId), id)
            entry
        } },
        onPaste = {
            submit {
                val token = clipboard.getText()?.text?.trim().orEmpty()
                if (token.isBlank()) { error = "请先复制 GitHub 令牌"; null }
                else service.validateAndSave(token, projectId)
            }
        },
        onGenerate = { open("https://github.com/settings/tokens/new?scopes=repo,read:user&description=Nexo") },
        onAuthorize = authorize.takeIf { BuildConfig.GITHUB_CLIENT_ID.isNotBlank() },
        onCopyAndOpen = { device?.let { clipboard.setText(AnnotatedString(it.userCode)); open(it.verificationUri) } },
        onDismiss = onDismiss,
    )
}
