package io.github.mangi.nexo.agent.connector

import android.content.Context
import io.github.mangi.nexo.agent.capability.CapabilityToolProvider
import io.github.mangi.nexo.agent.capability.RunHostBinding
import io.github.mangi.nexo.agent.capability.RunHostIdentity
import io.github.mangi.nexo.agent.capability.UnifiedSecretCustodian
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.AgentRunPauseException
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.fork.a2a.A2ASecretStore
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityAuthMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.ReplayPolicy
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import java.security.MessageDigest
import java.util.Date
import javax.mail.Message
import javax.mail.Session
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class MailSendRequest(
    val to: String,
    val subject: String,
    val body: String,
)

internal data class StoredMailCredential(
    val email: String,
    val login: MailLogin,
    val secret: String,
    val outlookClientId: String?,
    val grantRevision: String? = null,
) {
    override fun toString(): String = "StoredMailCredential(email=$email, login=$login, redacted)"
}

internal class MailRunSnapshot(
    val configuredPresetIds: List<String>,
) {
    fun bindings(
        context: Context,
        custodian: UnifiedSecretCustodian = UnifiedSecretCustodian(context),
        inboxChecker: (suspend (MailPreset) -> MailCheck)? = null,
        mailSender: (suspend (MailPreset, StoredMailCredential, MailSendRequest) -> Unit)? = null,
    ): List<RunHostBinding> {
        if (configuredPresetIds.isEmpty()) return emptyList()
        return listOf(
            MailCapabilityBusAdapter.binding(
                context = context,
                custodian = custodian,
                inboxChecker = inboxChecker,
                mailSender = mailSender,
            ),
        )
    }

    companion object {
        val EMPTY = MailRunSnapshot(emptyList())

        fun load(
            context: Context,
            custodian: UnifiedSecretCustodian = UnifiedSecretCustodian(context),
        ): MailRunSnapshot {
            val configured = MailDirectory.providers
                .filter { preset -> custodian.hasSecret(UnifiedSecretCustodian.mailAlias(preset.id)) }
                .map(MailPreset::id)
            return if (configured.isEmpty()) EMPTY else MailRunSnapshot(configured)
        }
    }
}

/**
 * Exposes configured [MailConnection] presets onto Nexo's unified capability bus as a single
 * [RunHostBinding] (`HostKind.CONNECTOR`, namespace `"mail"`):
 * - `mail_list_accounts`: [EffectClass.READ]
 * - `mail_check_inbox`: [EffectClass.READ] + [DataSensitivity.PRIVATE_READ_ONLY]
 * - `mail_send`: [EffectClass.EXTERNAL_SIDE_EFFECT] (triggers Option B RL3 + RL4 in PolicyEngine)
 */
internal object MailCapabilityBusAdapter {
    const val NAMESPACE = "mail"
    const val TOOL_LIST_ACCOUNTS = "mail_list_accounts"
    const val TOOL_CHECK_INBOX = "mail_check_inbox"
    const val TOOL_SEND = "mail_send"

    val TOOL_NAMES: Set<String> = setOf(TOOL_LIST_ACCOUNTS, TOOL_CHECK_INBOX, TOOL_SEND)

    fun dataSensitivityFor(toolName: String): DataSensitivity =
        if (toolName == TOOL_CHECK_INBOX) DataSensitivity.PRIVATE_READ_ONLY else DataSensitivity.NORMAL

    fun registrations(context: Context): List<UnifiedCapabilityRegistration> =
        registrations(UnifiedSecretCustodian(context.applicationContext))

    fun registrations(custodian: UnifiedSecretCustodian): List<UnifiedCapabilityRegistration> =
        MailDirectory.providers.mapNotNull { preset ->
            val alias = UnifiedSecretCustodian.mailAlias(preset.id)
            if (!custodian.hasSecret(alias)) return@mapNotNull null
            val parsed = runCatching { readCredential(custodian, preset) }.getOrNull()
            val authMode = when {
                parsed?.login == MailLogin.TOKEN || preset.id == "outlook_mail" -> CapabilityAuthMode.OAUTH2
                else -> CapabilityAuthMode.MAIL_CREDENTIAL
            }
            val tools = if (preset.id == "outlook_mail") {
                listOf(TOOL_LIST_ACCOUNTS, TOOL_CHECK_INBOX)
            } else {
                listOf(TOOL_LIST_ACCOUNTS, TOOL_CHECK_INBOX, TOOL_SEND)
            }
            UnifiedCapabilityRegistration(
                registrationId = "mail:${preset.id}",
                kind = CapabilityBusKind.MAIL,
                displayName = preset.name,
                namespace = NAMESPACE,
                authMode = authMode,
                enabled = true,
                credentialConfigured = true,
                healthStatus = if (parsed != null) {
                    UnifiedCapabilityRegistration.HEALTH_READY
                } else {
                    UnifiedCapabilityRegistration.HEALTH_DEGRADED
                },
                toolIds = tools,
                endpointSummary = "IMAP ${preset.imap} / SMTP ${preset.smtp}:${preset.smtpPort}",
                metadata = buildMap {
                    put("preset_id", preset.id)
                    parsed?.email?.let { put("email", it) }
                    put("can_send", (preset.id != "outlook_mail").toString())
                    put("secret_revision", custodian.secretRevision(alias))
                },
            )
        }

    fun descriptors(): List<ToolDescriptor> = listOf(
        ToolDescriptor(
            id = TOOL_LIST_ACCOUNTS,
            namespace = NAMESPACE,
            shortDescription = "列出本机已配置的邮箱连接账号",
            modelDescription = "List configured Nexo mail accounts (provider preset, email address, SMTP capability). Read-only; never exposes passwords or tokens.",
            inputSchemaRef = "nexo-connector://mail/$TOOL_LIST_ACCOUNTS/input",
            effectClass = EffectClass.READ,
            replayPolicy = ReplayPolicy.AUTOMATIC,
            timeoutMs = 15_000,
            hostKind = HostKind.CONNECTOR,
        ),
        ToolDescriptor(
            id = TOOL_CHECK_INBOX,
            namespace = NAMESPACE,
            shortDescription = "检查指定已配置邮箱的收件箱状态与数量（高敏隐私只读）",
            modelDescription = "Check IMAP inbox count and SMTP auth health for a configured Nexo mail account. Classified as PRIVATE_READ_ONLY.",
            inputSchemaRef = "nexo-connector://mail/$TOOL_CHECK_INBOX/input",
            effectClass = EffectClass.READ,
            replayPolicy = ReplayPolicy.AUTOMATIC,
            timeoutMs = 30_000,
            hostKind = HostKind.CONNECTOR,
        ),
        ToolDescriptor(
            id = TOOL_SEND,
            namespace = NAMESPACE,
            shortDescription = "通过已配置邮箱 SMTP 发送电子邮件（对外副作用，受安全红线保护）",
            modelDescription = "Send an outbound email via a configured Nexo SMTP mail account. External side effect subject to PolicyEngine RL3 (unsolicited messaging) and RL4 (sensitive egress).",
            inputSchemaRef = "nexo-connector://mail/$TOOL_SEND/input",
            effectClass = EffectClass.EXTERNAL_SIDE_EFFECT,
            replayPolicy = ReplayPolicy.REQUIRE_USER,
            timeoutMs = 45_000,
            hostKind = HostKind.CONNECTOR,
        ),
    )

    fun schemas(): JSONArray = JSONArray()
        .put(
            functionSchema(
                name = TOOL_LIST_ACCOUNTS,
                description = "List configured Nexo mail accounts (account_id, name, email, login method, can_send). Read-only.",
                properties = JSONObject(),
                required = emptyList(),
            ),
        )
        .put(
            functionSchema(
                name = TOOL_CHECK_INBOX,
                description = "Check inbox message count and connection status for a configured mail account. Returns PRIVATE_READ_ONLY mailbox data.",
                properties = JSONObject()
                    .put("account_id", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 64)),
                required = listOf("account_id"),
            ),
        )
        .put(
            functionSchema(
                name = TOOL_SEND,
                description = "Send an email from a configured SMTP mail account. Requires explicit user intent / local confirmation.",
                properties = JSONObject()
                    .put("account_id", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 64))
                    .put("to", JSONObject().put("type", "string").put("minLength", 3).put("maxLength", 254))
                    .put("subject", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 256))
                    .put("body", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 32_768)),
                required = listOf("account_id", "to", "subject", "body"),
            ),
        )

    fun binding(
        context: Context,
        custodian: UnifiedSecretCustodian = UnifiedSecretCustodian(context),
        inboxChecker: (suspend (MailPreset) -> MailCheck)? = null,
        mailSender: (suspend (MailPreset, StoredMailCredential, MailSendRequest) -> Unit)? = null,
    ): RunHostBinding {
        val appContext = context.applicationContext
        val connection = MailConnection(appContext, custodian.a2aSecretStore())
        val resolvedChecker: suspend (MailPreset) -> MailCheck = inboxChecker ?: { preset -> connection.check(preset) }
        val resolvedSender: suspend (MailPreset, StoredMailCredential, MailSendRequest) -> Unit =
            mailSender ?: ::sendViaSmtp
        val executor = MailCapabilityExecutor(custodian, resolvedChecker, resolvedSender)
        return RunHostBinding(
            id = RunHostIdentity.of("connector", NAMESPACE),
            tools = descriptors(),
            schemas = schemas(),
            executor = executor,
            available = { toolName ->
                toolName in TOOL_NAMES && hasAnyConfiguredAccount(custodian)
            },
            maxConcurrentCalls = 2,
            displayName = "Mail",
            recipient = { _ -> recipientSignature(custodian) },
        )
    }

    internal fun recipientSignature(custodian: UnifiedSecretCustodian): String? {
        val entries = MailDirectory.providers.mapNotNull { preset ->
            val rev = stableGrantRevision(custodian, preset)
            if (rev.isNullOrBlank()) null else "${preset.id}=$rev"
        }
        if (entries.isEmpty()) return null
        return JSONArray(entries).toString()
    }

    internal fun stableGrantRevision(custodian: UnifiedSecretCustodian, preset: MailPreset): String? {
        val alias = UnifiedSecretCustodian.mailAlias(preset.id)
        if (!custodian.hasSecret(alias)) return null
        val parsed = runCatching { readCredential(custodian, preset) }.getOrNull()
        val grantRev = parsed?.grantRevision?.takeIf(String::isNotBlank)
            ?: legacyGrantRevision(custodian.a2aSecretStore(), preset)
            ?: return null
        if (parsed == null) return grantRev
        return sha256Hex(
            listOf(
                preset.id,
                parsed.email.lowercase(),
                parsed.login.name,
                parsed.outlookClientId.orEmpty(),
                grantRev,
            ).joinToString("\u0000"),
        )
    }

    internal fun legacyGrantRevision(secrets: A2ASecretStore, preset: MailPreset): String? {
        val active = secrets.encryptedSnapshot("nexo-mail.${preset.id}")?.let { "cur:$it" }
            ?: secrets.encryptedSnapshot("eta-mail.${preset.id}")?.let { "ret:$it" }
            ?: return null
        return sha256Hex("mail-grant:${preset.id}\u0000$active")
    }

    internal fun hasAnyConfiguredAccount(custodian: UnifiedSecretCustodian): Boolean =
        MailDirectory.providers.any { preset -> custodian.hasSecret(UnifiedSecretCustodian.mailAlias(preset.id)) }

    internal fun readCredential(custodian: UnifiedSecretCustodian, preset: MailPreset): StoredMailCredential? {
        val raw = custodian.readSecret(UnifiedSecretCustodian.mailAlias(preset.id)) ?: return null
        val json = JSONObject(raw)
        val email = json.getString("email").trim()
        val login = MailLogin.valueOf(json.getString("login"))
        val secret = json.getString("credential")
        val clientId = if (preset.id == "outlook_mail" && !json.isNull("client_id")) {
            json.optString("client_id").takeIf(String::isNotBlank)
        } else null
        val grantRevision = if (!json.isNull("grant_revision")) {
            json.optString("grant_revision").takeIf(String::isNotBlank)
        } else null
        return StoredMailCredential(
            email = email,
            login = login,
            secret = secret,
            outlookClientId = clientId,
            grantRevision = grantRevision,
        )
    }

    private fun sha256Hex(input: String): String = MessageDigest.getInstance("SHA-256")
        .digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private suspend fun sendViaSmtp(
        preset: MailPreset,
        credential: StoredMailCredential,
        request: MailSendRequest,
    ) = withContext(Dispatchers.IO) {
        require(preset.id != "outlook_mail") { "Outlook 设备授权仅支持只读 IMAP，不支持 SMTP 发送" }
        val session = Session.getInstance(MailConnection.settings(preset, credential.login))
        val message = MimeMessage(session).apply {
            setFrom(InternetAddress(credential.email))
            setRecipients(Message.RecipientType.TO, InternetAddress.parse(request.to, false))
            setSubject(request.subject, Charsets.UTF_8.name())
            setSentDate(Date())
            setText(request.body, Charsets.UTF_8.name())
        }
        session.getTransport("smtp").use { transport ->
            transport.connect(preset.smtp, preset.smtpPort, credential.email, credential.secret)
            transport.sendMessage(message, message.allRecipients)
        }
    }

    private fun functionSchema(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String>,
    ): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put("description", description)
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put("properties", properties)
                        .put("required", JSONArray(required))
                        .put("additionalProperties", false),
                ),
        )
}

private class MailCapabilityExecutor(
    private val custodian: UnifiedSecretCustodian,
    private val inboxChecker: suspend (MailPreset) -> MailCheck,
    private val mailSender: suspend (MailPreset, StoredMailCredential, MailSendRequest) -> Unit,
) : CapabilityToolProvider {
    @Volatile
    private var closed = false

    override fun contains(toolName: String): Boolean = toolName in MailCapabilityBusAdapter.TOOL_NAMES

    override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
        if (closed) return failure("MAIL_EXECUTOR_CLOSED", "邮箱连接执行器已关闭")
        val args = runCatching { JSONObject(toolCall.argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "邮箱工具参数必须是 JSON object") }
        return when (toolCall.name) {
            MailCapabilityBusAdapter.TOOL_LIST_ACCOUNTS -> executeListAccounts()
            MailCapabilityBusAdapter.TOOL_CHECK_INBOX -> executeCheckInbox(args)
            MailCapabilityBusAdapter.TOOL_SEND -> executeSend(args)
            else -> failure("UNKNOWN_MAIL_TOOL", "未登记的邮箱工具：${toolCall.name}")
        }
    }

    private suspend fun executeListAccounts(): AgentToolProtocol.ToolResult = withContext(Dispatchers.IO) {
        val accounts = JSONArray()
        MailDirectory.providers.forEach { preset ->
            val alias = UnifiedSecretCustodian.mailAlias(preset.id)
            if (!custodian.hasSecret(alias)) return@forEach
            val parsed = runCatching { MailCapabilityBusAdapter.readCredential(custodian, preset) }.getOrNull()
            accounts.put(
                JSONObject()
                    .put("account_id", preset.id)
                    .put("name", preset.name)
                    .put("email", parsed?.email ?: "")
                    .put("login", parsed?.login?.name ?: "UNAVAILABLE")
                    .put("can_send", preset.id != "outlook_mail" && parsed != null)
                    .put("healthy", parsed != null),
            )
        }
        AgentToolProtocol.ToolResult(
            content = JSONObject()
                .put("ok", true)
                .put("count", accounts.length())
                .put("accounts", accounts)
                .toString(),
            sensitive = false,
            boundarySensitive = false,
        )
    }

    private suspend fun executeCheckInbox(args: JSONObject): AgentToolProtocol.ToolResult {
        val accountId = args.optString("account_id").trim()
        val preset = MailDirectory.find(accountId)
            ?: return failure("MAIL_ACCOUNT_UNKNOWN", "未知邮箱预设：$accountId")
        val credential = runCatching { MailCapabilityBusAdapter.readCredential(custodian, preset) }.getOrNull()
            ?: return failure("MAIL_ACCOUNT_NOT_CONFIGURED", "邮箱尚未配置或凭据不可用：$accountId")
        if (!RuntimeInvocationScope.isEgressRecipientCurrent()) {
            return failure("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", "邮箱连接凭据已变化，本次未执行")
        }
        return try {
            val check = inboxChecker(preset)
            AgentToolProtocol.ToolResult(
                content = JSONObject()
                    .put("ok", true)
                    .put("account_id", preset.id)
                    .put("name", preset.name)
                    .put("email", credential.email)
                    .put("inbox_count", check.inboxCount)
                    .put("outgoing_authenticated", check.outgoingAuthenticated ?: JSONObject.NULL)
                    .put("data_sensitivity", DataSensitivity.PRIVATE_READ_ONLY.wireValue)
                    .toString(),
                sensitive = true,
                boundarySensitive = true,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (paused: AgentRunPauseException) {
            throw paused
        } catch (_: Exception) {
            failure("MAIL_CHECK_FAILED", "检查收件箱失败，请确认邮箱授权和网络连接")
        }
    }

    private suspend fun executeSend(args: JSONObject): AgentToolProtocol.ToolResult {
        val accountId = args.optString("account_id").trim()
        val to = args.optString("to").trim()
        val subject = args.optString("subject").trim()
        val body = args.optString("body")
        if (!isValidEmailAddress(to)) {
            return failure("INVALID_RECIPIENT", "收件人邮箱地址格式无效")
        }
        if (subject.isBlank() || subject.any { it == '\r' || it == '\n' }) {
            return failure("INVALID_SUBJECT", "邮件主题无效")
        }
        if (body.isBlank()) {
            return failure("INVALID_BODY", "邮件正文不能为空")
        }
        val preset = MailDirectory.find(accountId)
            ?: return failure("MAIL_ACCOUNT_UNKNOWN", "未知邮箱预设：$accountId")
        if (preset.id == "outlook_mail") {
            return failure("MAIL_SEND_UNSUPPORTED_FOR_PROVIDER", "Outlook 设备授权暂不支持通过 SMTP 发信")
        }
        val credential = runCatching { MailCapabilityBusAdapter.readCredential(custodian, preset) }.getOrNull()
            ?: return failure("MAIL_ACCOUNT_NOT_CONFIGURED", "邮箱尚未配置或凭据不可用：$accountId")
        if (!RuntimeInvocationScope.isEgressRecipientCurrent()) {
            return failure("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", "邮箱凭据或接收方状态已变化，本次未发送邮件")
        }
        return try {
            mailSender(preset, credential, MailSendRequest(to = to, subject = subject, body = body))
            AgentToolProtocol.ToolResult(
                content = JSONObject()
                    .put("ok", true)
                    .put("account_id", preset.id)
                    .put("from", credential.email)
                    .put("to", to)
                    .put("subject", subject)
                    .put("sent", true)
                    .toString(),
                sensitive = true,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (paused: AgentRunPauseException) {
            throw paused
        } catch (_: Exception) {
            failure("MAIL_SEND_FAILED", "发送邮件失败，请检查 SMTP 配置和网络后确认状态")
        }
    }

    private fun isValidEmailAddress(address: String): Boolean =
        address.length in 3..254 &&
            address.count { it == '@' } == 1 &&
            address.first() != '@' &&
            address.last() != '@' &&
            address.none { it.isWhitespace() || it.isISOControl() }

    private fun failure(code: String, message: String): AgentToolProtocol.ToolResult =
        AgentToolProtocol.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
            sensitive = true,
            boundarySensitive = false,
        )

    override fun close() {
        closed = true
    }
}
