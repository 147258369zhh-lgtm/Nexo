package io.github.mangi.nexo.agent.connector

import android.content.Context
import com.sun.mail.iap.ProtocolException
import com.sun.mail.imap.IMAPSSLStore
import com.sun.mail.imap.protocol.IMAPProtocol
import io.github.mangi.nexo.fork.a2a.A2ASecretStore
import java.security.MessageDigest
import java.time.Instant
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.mail.AuthenticationFailedException
import javax.mail.Folder
import javax.mail.MessagingException
import javax.mail.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class MailLogin(val label: String) { CODE("授权码"), APP_PASSWORD("应用专用密码"), PASSWORD("邮箱密码"), TOKEN("OAuth 访问令牌") }

class MailPreset(
    val id: String,
    val name: String,
    val imap: String,
    val smtp: String,
    val smtpPort: Int = 465,
    vararg val login: MailLogin,
) {
    init { require(smtpPort in setOf(465, 587) && login.isNotEmpty()) }
}

object MailDirectory {
    private val code = MailLogin.CODE
    private val password = MailLogin.PASSWORD
    private val app = MailLogin.APP_PASSWORD
    private val oauth = MailLogin.TOKEN

    val providers = listOf(
        MailPreset("qq_mail", "QQ 邮箱", "imap.qq.com", "smtp.qq.com", 465, code),
        MailPreset("mail_163", "163 邮箱", "imap.163.com", "smtp.163.com", 465, code),
        MailPreset("mail_126", "126 邮箱", "imap.126.com", "smtp.126.com", 465, code),
        MailPreset("netease_qiye", "网易企业邮", "imap.qiye.163.com", "smtp.qiye.163.com", 465, code, password),
        MailPreset("tencent_exmail", "腾讯企业邮", "imap.exmail.qq.com", "smtp.exmail.qq.com", 465, code, password),
        MailPreset("aliyun_exmail", "阿里企业邮", "imap.qiye.aliyun.com", "smtp.qiye.aliyun.com", 465, code, password),
        MailPreset("mail_139", "139 邮箱", "imap.139.com", "smtp.139.com", 465, code),
        MailPreset("mail_189", "189 邮箱", "imap.189.cn", "smtp.189.cn", 465, code),
        MailPreset("sina_mail", "新浪邮箱", "imap.sina.com", "smtp.sina.com", 465, code),
        MailPreset("sohu_mail", "搜狐邮箱", "imap.sohu.com", "smtp.sohu.com", 465, code),
        MailPreset("mail_21cn", "21CN 邮箱", "imap.21cn.com", "smtp.21cn.com", 465, code),
        MailPreset("feishu_mail", "飞书邮箱", "imap.feishu.cn", "smtp.feishu.cn", 465, password),
        MailPreset("gmail", "Gmail", "imap.gmail.com", "smtp.gmail.com", 587, app, oauth),
        MailPreset("outlook_mail", "Outlook", "outlook.office365.com", "smtp.office365.com", 587, oauth),
        MailPreset("yahoo_mail", "Yahoo 邮箱", "imap.mail.yahoo.com", "smtp.mail.yahoo.com", 465, app),
        MailPreset("icloud_mail", "iCloud 邮箱", "imap.mail.me.com", "smtp.mail.me.com", 587, app),
        MailPreset("zoho_mail", "Zoho 邮箱", "imap.zoho.com", "smtp.zoho.com", 465, app, password),
        MailPreset("gmx_mail", "GMX 邮箱", "imap.gmx.com", "mail.gmx.com", 587, password),
        MailPreset("fastmail", "Fastmail", "imap.fastmail.com", "smtp.fastmail.com", 465, app),
        MailPreset("aol_mail", "AOL 邮箱", "imap.aol.com", "smtp.aol.com", 465, app),
    )
    fun find(id: String): MailPreset? = providers.find { it.id == id }
}

data class MailAccountStatus(val email: String, val login: MailLogin, val outlookClientId: String? = null)
data class MailCheck(val inboxCount: Int, val outgoingAuthenticated: Boolean?)

/** Credentials are encrypted locally with a Keystore-backed key. Connection checks never send mail. */
class MailConnection(
    context: Context,
    private val secrets: A2ASecretStore = A2ASecretStore(context.applicationContext),
    private val outlook: OutlookDeviceAuthorization = OutlookDeviceAuthorization(),
    private val now: () -> Instant = Instant::now,
    private val outlookInbox: (MailPreset, String, String) -> Int = ::openOutlookInbox,
) {

    suspend fun account(preset: MailPreset): MailAccountStatus? = withContext(Dispatchers.IO) {
        read(preset)?.let {
            MailAccountStatus(it.getString("email"), MailLogin.valueOf(it.getString("login")), outlookClientId(preset, it))
        }
    }

    suspend fun save(preset: MailPreset, email: String, method: MailLogin, credential: String) = withContext(Dispatchers.IO) {
        require(preset.id != "outlook_mail" && MailDirectory.find(preset.id) === preset)
        val address = mailboxAddress(email)
        require(method in preset.login && credential.length in 1..8_192 && credential.isNotBlank() && credential.none(Char::isISOControl))
        ConnectorCredentialAliases.mail(preset).save(
            secrets,
            JSONObject()
                .put("email", address)
                .put("login", method.name)
                .put("credential", credential)
                .put("grant_revision", UUID.randomUUID().toString())
                .toString(),
        )
    }

    suspend fun beginOutlookAuthorization(preset: MailPreset, email: String, clientId: String): OutlookDeviceAuthorization.Challenge {
        requireOutlook(preset)
        mailboxAddress(email)
        return outlook.begin(clientId.trim())
    }

    suspend fun finishOutlookAuthorization(preset: MailPreset, email: String, challenge: OutlookDeviceAuthorization.Challenge) {
        requireOutlook(preset)
        val address = mailboxAddress(email)
        val grant = outlook.await(challenge)
        withContext(Dispatchers.IO) {
            coroutineContext.ensureActive()
            try {
                outlookInbox(preset, address, grant.accessToken)
            } catch (_: AuthenticationFailedException) {
                throw OutlookAuthorizationException(OutlookAuthorizationException.Kind.REJECTED)
            } catch (_: MessagingException) {
                throw OutlookAuthorizationException(OutlookAuthorizationException.Kind.NETWORK)
            }
            coroutineContext.ensureActive()
            saveOutlook(preset, address, grant)
        }
    }

    suspend fun disconnect(preset: MailPreset) = withContext(Dispatchers.IO) { ConnectorCredentialAliases.mail(preset).delete(secrets) }

    suspend fun check(preset: MailPreset): MailCheck = withContext(Dispatchers.IO) {
        require(MailDirectory.find(preset.id) === preset)
        val isOutlook = preset.id == "outlook_mail"
        val account = read(preset) ?: if (isOutlook) {
            throw OutlookAuthorizationException(OutlookAuthorizationException.Kind.EXPIRED)
        } else {
            error("Mail account not configured: ${preset.id}")
        }
        val method = MailLogin.valueOf(account.getString("login"))
        check(method in preset.login)
        val session = Session.getInstance(settings(preset, method))
        val email = account.getString("email")
        val clientId = outlookClientId(preset, account)
        if (isOutlook && clientId == null) throw OutlookAuthorizationException(OutlookAuthorizationException.Kind.EXPIRED)
        val accessToken = account.getString("credential")
        val credential = if (clientId == null) accessToken else {
            val expiresAt = Instant.ofEpochMilli(account.getLong("expires"))
            val currentNow = now()
            if (expiresAt.isAfter(currentNow.plusSeconds(60))) {
                accessToken
            } else {
                refreshOutlookSerialized(preset = preset, previousAccessToken = accessToken)
            }
        }
        coroutineContext.ensureActive()
        val inbox = if (isOutlook) outlookInbox(preset, email, credential) else session.getStore("imaps").use {
            it.connect(preset.imap, 993, email, credential)
            it.getFolder("INBOX").messageCount
        }
        val outbound = if (isOutlook) null else runCatching {
            session.getTransport("smtp").use { transport -> transport.connect(preset.smtp, preset.smtpPort, email, credential) }
        }.isSuccess
        MailCheck(inbox, outbound)
    }

    private suspend fun refreshOutlookSerialized(preset: MailPreset, previousAccessToken: String): String =
        refreshMutex(preset.id).withLock {
            // Double-check after acquiring per-account mutex so concurrent callers reuse a newly
            // refreshed access token instead of double-consuming Microsoft's refresh token.
            val rawBefore = ConnectorCredentialAliases.mail(preset).load(secrets)
                ?: throw OutlookAuthorizationException(OutlookAuthorizationException.Kind.EXPIRED)
            val latest = JSONObject(rawBefore)
            val latestClientId = outlookClientId(preset, latest)
                ?: throw OutlookAuthorizationException(OutlookAuthorizationException.Kind.EXPIRED)
            val latestEmail = latest.getString("email")
            val latestAccess = latest.getString("credential")
            val latestExpiresAt = Instant.ofEpochMilli(latest.getLong("expires"))
            val latestRefresh = latest.optString("refresh").takeIf { !latest.isNull("refresh") && it.isNotBlank() }
            val lockedNow = now()
            if (latestExpiresAt.isAfter(lockedNow.plusSeconds(60)) ||
                (latestAccess != previousAccessToken && latestExpiresAt.isAfter(lockedNow))
            ) {
                return@withLock latestAccess
            }
            if (latestRefresh == null) {
                if (latestExpiresAt.isAfter(lockedNow)) return@withLock latestAccess
                throw OutlookAuthorizationException(OutlookAuthorizationException.Kind.EXPIRED)
            }
            val stableRevision = latest.optString("grant_revision")
                .takeIf { !latest.isNull("grant_revision") && it.isNotBlank() }
                ?: legacyGrantRevision(secrets, preset)
            val updated = withContext(NonCancellable) {
                try {
                    outlook.refresh(
                        OutlookDeviceAuthorization.Grant(latestClientId, latestAccess, latestRefresh, latestExpiresAt),
                    ).also { refreshed ->
                        saveOutlook(preset, latestEmail, refreshed, preserveGrantRevision = stableRevision)
                    }
                } catch (failure: OutlookAuthorizationException) {
                    if (failure.kind == OutlookAuthorizationException.Kind.EXPIRED &&
                        ConnectorCredentialAliases.mail(preset).load(secrets) == rawBefore
                    ) {
                        // Clear invalidated refresh/credential state on invalid_grant / expired_token
                        // so subsequent runs prompt re-auth instead of retrying a dead refresh token.
                        runCatching { ConnectorCredentialAliases.mail(preset).delete(secrets) }
                    }
                    throw failure
                }
            }
            updated.accessToken
        }

    private fun requireOutlook(preset: MailPreset) {
        require(preset.id == "outlook_mail" && MailDirectory.find(preset.id) === preset)
    }

    private fun outlookClientId(preset: MailPreset, account: JSONObject): String? =
        if (preset.id != "outlook_mail" || account.isNull("client_id")) null else account.getString("client_id")

    private fun saveOutlook(
        preset: MailPreset,
        email: String,
        grant: OutlookDeviceAuthorization.Grant,
        preserveGrantRevision: String? = null,
    ) {
        val revision = preserveGrantRevision?.takeIf(String::isNotBlank) ?: UUID.randomUUID().toString()
        ConnectorCredentialAliases.mail(preset).save(
            secrets,
            JSONObject()
                .put("email", email)
                .put("login", MailLogin.TOKEN.name)
                .put("client_id", grant.clientId)
                .put("credential", grant.accessToken)
                .put("expires", grant.expiresAt.toEpochMilli())
                .put("refresh", grant.refreshToken ?: JSONObject.NULL)
                .put("grant_revision", revision)
                .toString(),
        )
    }

    private fun mailboxAddress(email: String): String = email.trim().also { address ->
        require(address.length in 3..254 && address.count { it == '@' } == 1 && address.first() != '@' && address.last() != '@' &&
            address.none { it.isWhitespace() || it.isISOControl() })
    }

    private fun read(preset: MailPreset) = ConnectorCredentialAliases.mail(preset).load(secrets)?.let(::JSONObject)

    companion object {
        fun legacyGrantRevision(secrets: A2ASecretStore, preset: MailPreset): String? {
            val active = secrets.encryptedSnapshot("nexo-mail.${preset.id}")?.let { "cur:$it" }
                ?: secrets.encryptedSnapshot("eta-mail.${preset.id}")?.let { "ret:$it" }
                ?: return null
            return grantDigest("mail-grant:${preset.id}\u0000$active")
        }

        fun grantDigest(input: String): String = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private val refreshMutexes = ConcurrentHashMap<String, Mutex>()

        fun refreshMutex(presetId: String): Mutex =
            refreshMutexes.computeIfAbsent(presetId) { Mutex() }

        fun settings(preset: MailPreset, method: MailLogin): Properties = Properties().apply {
            for (protocol in listOf("imaps", "smtp")) {
                setProperty("mail.$protocol.connectiontimeout", "12000")
                setProperty("mail.$protocol.timeout", "12000")
                setProperty("mail.$protocol.writetimeout", "12000")
                setProperty("mail.$protocol.ssl.checkserveridentity", "true")
                if (method == MailLogin.TOKEN) setProperty("mail.$protocol.auth.mechanisms", "XOAUTH2")
            }
            setProperty("mail.imaps.ssl.enable", "true")
            setProperty("mail.smtp.auth", "true")
            setProperty("mail.smtp.ssl.enable", (preset.smtpPort == 465).toString())
            setProperty("mail.smtp.starttls.enable", (preset.smtpPort == 587).toString())
            setProperty("mail.smtp.starttls.required", (preset.smtpPort == 587).toString())
            setProperty("mail.debug", "false")
            setProperty("mail.debug.auth", "false")
        }
    }
}

private fun openOutlookInbox(preset: MailPreset, email: String, token: String): Int =
    OutlookImapsStore(Session.getInstance(MailConnection.settings(preset, MailLogin.TOKEN))).use { store ->
        store.connect(preset.imap, 993, email, token)
        val inbox = store.getFolder("INBOX")
        inbox.open(Folder.READ_ONLY)
        try { inbox.messageCount } finally { inbox.close(false) }
    }

/** JavaMail can fall back to IMAP LOGIN if the requested mechanism isn't advertised. */
private class OutlookImapsStore(session: Session) : IMAPSSLStore(session, null) {
    override fun preLogin(protocol: IMAPProtocol) {
        if (!protocol.hasCapability("AUTH=XOAUTH2")) throw ProtocolException("Outlook requires XOAUTH2")
    }
}
