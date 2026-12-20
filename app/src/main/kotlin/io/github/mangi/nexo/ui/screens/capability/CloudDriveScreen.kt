package io.github.mangi.nexo.ui.screens.capability

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import io.github.mangi.nexo.agent.connector.CloudDrive115
import io.github.mangi.nexo.agent.connector.CloudDrive123
import io.github.mangi.nexo.agent.connector.CloudDriveEntry
import io.github.mangi.nexo.agent.connector.CloudDriveProtocolException
import io.github.mangi.nexo.agent.connector.CloudDriveProvider
import io.github.mangi.nexo.agent.connector.CloudDriveReadOnly
import io.github.mangi.nexo.agent.connector.CloudDriveToken
import io.github.mangi.nexo.agent.connector.ConnectorCredentialAliases
import io.github.mangi.nexo.agent.connector.isHeaderToken
import io.github.mangi.nexo.fork.a2a.A2ASecretStore
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun CloudDriveScreen(is115: Boolean, onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val variant = if (is115) CloudDriveProvider.DRIVE_115 else CloudDriveProvider.DRIVE_123
    val drive115 = remember { CloudDrive115() }
    val drive123 = remember { CloudDrive123() }
    val drive: CloudDriveReadOnly = if (is115) drive115 else drive123
    val secrets = remember(context) { A2ASecretStore(context) }
    val credentialAliases = ConnectorCredentialAliases.drive(variant)
    var grant by remember(variant) { mutableStateOf<SavedDriveGrant?>(null) }
    var reauthorizing by remember(variant) { mutableStateOf(false) }
    val registered115Id = io.github.mangi.nexo.BuildConfig.DRIVE_115_APP_ID.takeIf { is115 && it.isNotBlank() }
    var clientId by remember(variant) { mutableStateOf(registered115Id.orEmpty()) }
    var clientSecret by remember(variant) { mutableStateOf("") }
    var message by remember(variant) { mutableStateOf<String?>(null) }
    var qr by remember(variant) { mutableStateOf<Bitmap?>(null) }
    var loading by remember(variant) { mutableStateOf(true) }
    var job by remember(variant) { mutableStateOf<Job?>(null) }
    var folders by remember(variant) { mutableStateOf<List<CloudDriveEntry>>(emptyList()) }
    var rows by remember(variant) { mutableStateOf<List<CloudDriveEntry>?>(null) }
    var next by remember(variant) { mutableStateOf<String?>(null) }
    val folderId = folders.lastOrNull()?.id ?: "0"
    val working = loading || job != null
    val canBrowse = grant?.let { it.token.expiresAt.isAfter(Instant.now()) || it.refresh115 != null } == true
    val showSetup = !canBrowse || reauthorizing

    LaunchedEffect(variant) {
        try {
            grant = withContext(Dispatchers.IO) {
                credentialAliases.load(secrets)?.let(::JSONObject)?.let {
                    val refresh = if (is115) (it.opt("refresh") as? String)?.takeIf(String::isHeaderToken) else null
                    SavedDriveGrant(CloudDriveToken(variant, it.getString("token"), Instant.ofEpochMilli(it.getLong("expires"))), refresh)
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { message = "凭据无法读取，请重新授权" }
        finally { loading = false }
    }
    fun run(failure: String, block: suspend () -> Unit) {
        if (working) return
        message = null
        job = scope.launch(start = CoroutineStart.LAZY) {
            try { block() }
            catch (_: kotlinx.coroutines.TimeoutCancellationException) { message = "扫码已超时，请重新发起" }
            catch (e: CancellationException) { throw e }
            catch (e: CloudDriveProtocolException) {
                message = when {
                    e.kind == CloudDriveProtocolException.Kind.RATE_LIMITED -> "请求过于频繁，请稍后重试"
                    e.providerCode == 40140116L || e.providerCode == 40140119L -> "115 授权已失效，请重新扫码"
                    e.httpStatus == 403 -> "服务未允许此操作，请检查开放平台权限"
                    else -> failure
                }
            }
            catch (_: Exception) { message = failure }
            finally { qr = null; job = null }
        }
        job?.start()
    }
    suspend fun persist(authorized: SavedDriveGrant) {
        withContext(Dispatchers.IO) {
            credentialAliases.save(secrets, JSONObject().put("token", authorized.token.accessToken)
                .put("expires", authorized.token.expiresAt.toEpochMilli()).put("refresh", authorized.refresh115).toString())
        }
        grant = authorized
    }
    suspend fun save(authorized: SavedDriveGrant) {
        // An exchanged token is not a working drive connection until it can read that drive.
        val root = drive.listFolder(authorized.token, "0", null)
        persist(authorized)
        clientSecret = ""
        reauthorizing = false
        folders = emptyList(); rows = root.entries; next = root.nextCursor
        message = "授权已保存，根目录已验证"
    }
    fun browse(folder: String, trail: List<CloudDriveEntry>, cursor: String? = null) {
        val current = grant ?: return
        run("未能读取目录，请检查连接或重新授权") {
            val page = if (is115 && current.refresh115 != null) {
                drive115.listAuthorizedFolder(CloudDrive115.Authorization(current.token, current.refresh115), folder, cursor) {
                    persist(SavedDriveGrant(it.token, it.refreshToken))
                }
            } else drive.listFolder(current.token, folder, cursor)
            val old = if (cursor == null) emptyList() else rows.orEmpty()
            rows = (old + page.entries).distinctBy { it.id }
            folders = trail
            next = page.nextCursor
        }
    }
    fun back() {
        when {
            job != null -> { job?.cancel(); message = null }
            loading -> Unit
            reauthorizing -> { reauthorizing = false; clientSecret = ""; message = null }
            canBrowse && folders.isNotEmpty() -> folders.dropLast(1).let { browse(it.lastOrNull()?.id ?: "0", it) }
            else -> onBack()
        }
    }
    EntryBackHandler(onBack = ::back)
    MiuixScaffoldPage(title = if (is115) "115 云盘" else "123 云盘", compactTitle = true, onBack = ::back,
        actions = {
            if (job != null) NexoCompactAction("取消", onClick = { job?.cancel(); message = null })
            else if (showSetup) NexoCompactAction(if (is115) "扫码登录" else "连接", selected = true,
                enabled = !working && clientId.isNotBlank() && (is115 || clientSecret.isNotBlank()), onClick = {
                    val id = clientId.trim()
                    val secret = clientSecret
                    run(if (is115) "授权未完成，请检查 AppID 或重新扫码" else "连接失败，请检查开放平台凭据") {
                        if (is115) withTimeout(180_000) {
                            val attempt = drive115.beginAuthorization(id)
                            qr = withContext(Dispatchers.Default) { renderDriveQr(attempt.qrPayload) }
                            message = "请使用 115 App 扫码"
                            while (true) {
                                val progress = try { drive115.pollAuthorization(attempt) }
                                catch (failure: CloudDriveProtocolException) {
                                    if (failure.kind != CloudDriveProtocolException.Kind.TIMEOUT) throw failure
                                    delay(1200)
                                    continue
                                }
                                when (progress) {
                                    CloudDrive115.QrProgress.AwaitingScan -> Unit
                                    CloudDrive115.QrProgress.AwaitingConfirmation -> message = "已扫码，请在 115 App 中确认"
                                    CloudDrive115.QrProgress.Invalidated, CloudDrive115.QrProgress.Expired -> {
                                        message = "二维码已过期，请重新发起"
                                        break
                                    }
                                    CloudDrive115.QrProgress.Cancelled -> {
                                        message = "已取消扫码授权"
                                        break
                                    }
                                    is CloudDrive115.QrProgress.Confirmed -> {
                                        val authorization = drive115.finishAuthorization(progress)
                                        save(SavedDriveGrant(authorization.token, authorization.refreshToken))
                                        break
                                    }
                                }
                                delay(1200)
                            }
                        } else save(SavedDriveGrant(drive123.exchangeCredentials(id, secret)))
                    }
                })
        }) {
        if (showSetup && qr == null && !loading) item {
            NexoSettingsGroup {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (registered115Id == null) NexoTextField(clientId, { clientId = it.take(128) }, label = if (is115) "AppID" else "Client ID",
                        singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                    if (!is115) NexoTextField(clientSecret, { clientSecret = it.take(1024) }, label = "Client Secret",
                        singleLine = true, visualTransformation = PasswordVisualTransformation(), enabled = !working,
                        modifier = Modifier.fillMaxWidth())
                }
                DetailListRow("打开官方开放平台", icon = NexoIcons.Cloud, enabled = !working, onClick = {
                    val url = if (is115) "https://open.115.com/" else "https://www.123pan.com/developer"
                    if (!openMailCloudProviderPage(context, url)) message = "无法打开浏览器：$url"
                })
            }
        }
        qr?.let { bitmap -> item {
            NexoSettingsGroup {
                Column(Modifier.fillMaxWidth().padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Image(bitmap.asImageBitmap(), contentDescription = "115 授权二维码", Modifier.size(244.dp))
                }
            }
        } }
        if (grant != null && qr == null) item {
            NexoSettingsGroup {
                if (!showSetup) {
                    DetailListRow("检查连接并浏览文件", icon = NexoIcons.Cloud, enabled = !working,
                        onClick = { browse(folderId, folders) })
                    DetailListRow("重新授权", icon = NexoIcons.Refresh, enabled = !working,
                        onClick = { reauthorizing = true; message = null })
                }
                DetailListRow("移除本机凭据", icon = NexoIcons.LinkOff, enabled = !working, onClick = {
                    run("未能移除凭据") {
                        withContext(Dispatchers.IO) { credentialAliases.delete(secrets) }
                        grant = null; rows = null; folders = emptyList(); next = null
                        reauthorizing = false; clientSecret = ""
                    }
                })
            }
        }
        if (rows != null && !showSetup) {
            item { NexoSettingsSmallTitle(folders.lastOrNull()?.name ?: "根目录") }
            if (rows.orEmpty().isEmpty()) item {
                Text("此目录没有文件", Modifier.padding(20.dp), style = MiuixTheme.textStyles.body2)
            }
            items(rows.orEmpty(), key = { it.id }) { entry ->
                NexoSettingsGroup {
                    DetailListRow(entry.name, icon = if (entry.isFolder) NexoIcons.Folder else NexoIcons.Description,
                        enabled = !working, onClick = (if (entry.isFolder) ({ browse(entry.id, folders + entry) }) else null))
                }
            }
            next?.let { cursor -> item { NexoTextButton("加载更多", enabled = !working, onClick = { browse(folderId, folders, cursor) }) } }
        }
        if (working || message != null) item {
            Text(message ?: "处理中…", Modifier.padding(horizontal = 20.dp, vertical = 12.dp), style = MiuixTheme.textStyles.body2)
        }
    }
}

private class SavedDriveGrant(val token: CloudDriveToken, val refresh115: String? = null) {
    override fun toString(): String = "SavedDriveGrant(redacted)"
}

private fun renderDriveQr(payload: String): Bitmap {
    require(payload.length in 1..2048)
    val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 600, 600)
    val colors = IntArray(matrix.width * matrix.height) { index ->
        if (matrix[index % matrix.width, index / matrix.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(colors, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}

