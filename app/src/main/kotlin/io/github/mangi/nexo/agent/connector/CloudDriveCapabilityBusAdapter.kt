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
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.ReplayPolicy
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class StoredCloudDriveGrant(
    val provider: CloudDriveProvider,
    val token: CloudDriveToken,
    val refreshToken: String? = null,
    val grantRevision: String? = null,
) {
    override fun toString(): String = "StoredCloudDriveGrant(provider=$provider, redacted)"
}

internal class CloudDriveRunSnapshot(
    val configuredProviders: List<CloudDriveProvider>,
) {
    fun bindings(
        context: Context,
        custodian: UnifiedSecretCustodian = UnifiedSecretCustodian(context),
        drive115: CloudDrive115 = CloudDrive115(),
        drive123: CloudDrive123 = CloudDrive123(),
        now: () -> Instant = Instant::now,
    ): List<RunHostBinding> {
        if (configuredProviders.isEmpty()) return emptyList()
        return listOf(
            CloudDriveCapabilityBusAdapter.binding(
                context = context,
                custodian = custodian,
                drive115 = drive115,
                drive123 = drive123,
                now = now,
            ),
        )
    }

    companion object {
        val EMPTY = CloudDriveRunSnapshot(emptyList())

        fun load(
            context: Context,
            custodian: UnifiedSecretCustodian = UnifiedSecretCustodian(context),
        ): CloudDriveRunSnapshot {
            val configured = CloudDriveProvider.entries.filter { provider ->
                custodian.hasSecret(UnifiedSecretCustodian.cloudAlias(provider))
            }
            return if (configured.isEmpty()) EMPTY else CloudDriveRunSnapshot(configured)
        }
    }
}

/**
 * Exposes configured [CloudDrive115] / [CloudDrive123] accounts onto Nexo's unified capability bus
 * as a single [RunHostBinding] (`HostKind.CONNECTOR`, namespace `"cloud_drive"`):
 * - `drive_status`: [EffectClass.READ]
 * - `drive_list_folder`: [EffectClass.READ] (automatically refreshes 115 tokens via [UnifiedSecretCustodian])
 */
internal object CloudDriveCapabilityBusAdapter {
    const val NAMESPACE = "cloud_drive"
    const val TOOL_STATUS = "drive_status"
    const val TOOL_LIST_FOLDER = "drive_list_folder"

    val TOOL_NAMES: Set<String> = setOf(TOOL_STATUS, TOOL_LIST_FOLDER)

    fun registrations(context: Context): List<UnifiedCapabilityRegistration> =
        registrations(UnifiedSecretCustodian(context.applicationContext))

    fun registrations(
        custodian: UnifiedSecretCustodian,
        now: () -> Instant = Instant::now,
    ): List<UnifiedCapabilityRegistration> = CloudDriveProvider.entries.mapNotNull { provider ->
        val alias = UnifiedSecretCustodian.cloudAlias(provider)
        if (!custodian.hasSecret(alias)) return@mapNotNull null
        val grant = runCatching { readGrant(custodian, provider) }.getOrNull()
        val currentNow = now()
        val health = when {
            grant == null -> UnifiedCapabilityRegistration.HEALTH_DEGRADED
            grant.token.expiresAt.isAfter(currentNow) || grant.refreshToken != null ->
                UnifiedCapabilityRegistration.HEALTH_READY
            else -> UnifiedCapabilityRegistration.HEALTH_NEEDS_AUTH
        }
        val code = providerCode(provider)
        UnifiedCapabilityRegistration(
            registrationId = "cloud_drive:$code",
            kind = CapabilityBusKind.CLOUD_DRIVE,
            displayName = if (provider == CloudDriveProvider.DRIVE_115) "115 云盘" else "123 云盘",
            namespace = NAMESPACE,
            authMode = CapabilityAuthMode.CLOUD_TOKEN,
            enabled = true,
            credentialConfigured = true,
            healthStatus = health,
            toolIds = listOf(TOOL_STATUS, TOOL_LIST_FOLDER),
            endpointSummary = if (provider == CloudDriveProvider.DRIVE_115) {
                "https://proapi.115.com/open/ufile/files"
            } else {
                "https://open-api.123pan.com/api/v2/file/list"
            },
            metadata = buildMap {
                put("provider", code)
                put("can_refresh", (grant?.refreshToken != null).toString())
                grant?.token?.expiresAt?.toEpochMilli()?.let { put("expires_at_ms", it.toString()) }
                put("secret_revision", custodian.secretRevision(alias))
            },
        )
    }

    fun descriptors(): List<ToolDescriptor> = listOf(
        ToolDescriptor(
            id = TOOL_STATUS,
            namespace = NAMESPACE,
            shortDescription = "查询已配置的 115 / 123 云盘连接与令牌状态",
            modelDescription = "Inspect configured Nexo cloud drive connections (115 / 123), token expiry, and refresh capability. Read-only; never exposes access tokens.",
            inputSchemaRef = "nexo-connector://cloud_drive/$TOOL_STATUS/input",
            effectClass = EffectClass.READ,
            replayPolicy = ReplayPolicy.AUTOMATIC,
            timeoutMs = 15_000,
            hostKind = HostKind.CONNECTOR,
        ),
        ToolDescriptor(
            id = TOOL_LIST_FOLDER,
            namespace = NAMESPACE,
            shortDescription = "浏览已配置 115 / 123 云盘目录中的文件与子文件夹",
            modelDescription = "Read-only directory listing for configured 115 or 123 cloud drive accounts; handles 115 token refresh through UnifiedSecretCustodian.",
            inputSchemaRef = "nexo-connector://cloud_drive/$TOOL_LIST_FOLDER/input",
            effectClass = EffectClass.READ,
            replayPolicy = ReplayPolicy.AUTOMATIC,
            timeoutMs = 45_000,
            hostKind = HostKind.CONNECTOR,
        ),
    )

    fun schemas(): JSONArray = JSONArray()
        .put(
            functionSchema(
                name = TOOL_STATUS,
                description = "Check status of configured 115 and 123 cloud drive accounts. Read-only.",
                properties = JSONObject()
                    .put("provider", JSONObject().put("type", "string").put("enum", JSONArray(listOf("115", "123")))),
                required = emptyList(),
            ),
        )
        .put(
            functionSchema(
                name = TOOL_LIST_FOLDER,
                description = "List entries inside a 115 or 123 cloud drive folder (folder_id defaults to '0' for root). Read-only.",
                properties = JSONObject()
                    .put("provider", JSONObject().put("type", "string").put("enum", JSONArray(listOf("115", "123"))))
                    .put("folder_id", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 32))
                    .put("cursor", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 32))
                    .put("page_size", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 100)),
                required = listOf("provider"),
            ),
        )

    fun binding(
        context: Context,
        custodian: UnifiedSecretCustodian = UnifiedSecretCustodian(context),
        drive115: CloudDrive115 = CloudDrive115(),
        drive123: CloudDrive123 = CloudDrive123(),
        now: () -> Instant = Instant::now,
    ): RunHostBinding {
        val executor = CloudDriveCapabilityExecutor(custodian, drive115, drive123, now)
        return RunHostBinding(
            id = RunHostIdentity.of("connector", NAMESPACE),
            tools = descriptors(),
            schemas = schemas(),
            executor = executor,
            available = { toolName ->
                toolName in TOOL_NAMES && hasAnyConfiguredProvider(custodian)
            },
            maxConcurrentCalls = 2,
            displayName = "Cloud Drive",
            recipient = { _ -> recipientSignature(custodian) },
        )
    }

    private val refreshMutexes = ConcurrentHashMap<CloudDriveProvider, Mutex>()

    internal fun refreshMutex(provider: CloudDriveProvider): Mutex =
        refreshMutexes.computeIfAbsent(provider) { Mutex() }

    internal fun hasAnyConfiguredProvider(custodian: UnifiedSecretCustodian): Boolean =
        CloudDriveProvider.entries.any { provider ->
            custodian.hasSecret(UnifiedSecretCustodian.cloudAlias(provider))
        }

    internal fun recipientSignature(custodian: UnifiedSecretCustodian): String? {
        val entries = CloudDriveProvider.entries.mapNotNull { provider ->
            val rev = stableGrantRevision(custodian, provider)
            if (rev.isNullOrBlank()) null else "${providerCode(provider)}=$rev"
        }
        if (entries.isEmpty()) return null
        return JSONArray(entries).toString()
    }

    internal fun stableGrantRevision(
        custodian: UnifiedSecretCustodian,
        provider: CloudDriveProvider,
    ): String? {
        val alias = UnifiedSecretCustodian.cloudAlias(provider)
        if (!custodian.hasSecret(alias)) return null
        val parsed = runCatching { readGrant(custodian, provider) }.getOrNull()
        return parsed?.grantRevision?.takeIf(String::isNotBlank)
            ?: legacyGrantRevision(custodian.a2aSecretStore(), provider)
    }

    internal fun legacyGrantRevision(secrets: A2ASecretStore, provider: CloudDriveProvider): String? {
        val (curAlias, retAlias) = when (provider) {
            CloudDriveProvider.DRIVE_115 -> "nexo-drive.115" to "eta-drive.115"
            CloudDriveProvider.DRIVE_123 -> "nexo-drive.123" to "eta-drive.123"
        }
        val active = secrets.encryptedSnapshot(curAlias)?.let { "cur:$it" }
            ?: secrets.encryptedSnapshot(retAlias)?.let { "ret:$it" }
            ?: return null
        return sha256Hex("cloud-grant:${providerCode(provider)}\u0000$active")
    }

    internal fun readGrant(
        custodian: UnifiedSecretCustodian,
        provider: CloudDriveProvider,
    ): StoredCloudDriveGrant? {
        val raw = custodian.readSecret(UnifiedSecretCustodian.cloudAlias(provider)) ?: return null
        val json = JSONObject(raw)
        val token = CloudDriveToken(
            provider = provider,
            accessToken = json.getString("token"),
            expiresAt = Instant.ofEpochMilli(json.getLong("expires")),
        )
        val refresh = if (provider == CloudDriveProvider.DRIVE_115) {
            (json.opt("refresh") as? String)?.takeIf(String::isHeaderToken)
        } else null
        val grantRevision = (json.opt("grant_revision") as? String)?.takeIf(String::isNotBlank)
        return StoredCloudDriveGrant(
            provider = provider,
            token = token,
            refreshToken = refresh,
            grantRevision = grantRevision,
        )
    }

    internal fun persist115Authorization(
        custodian: UnifiedSecretCustodian,
        authorization: CloudDrive115.Authorization,
        preserveGrantRevision: String? = null,
    ) {
        val revision = preserveGrantRevision?.takeIf(String::isNotBlank) ?: UUID.randomUUID().toString()
        val encoded = JSONObject()
            .put("token", authorization.token.accessToken)
            .put("expires", authorization.token.expiresAt.toEpochMilli())
            .put("refresh", authorization.refreshToken)
            .put("grant_revision", revision)
            .toString()
        custodian.writeSecret(UnifiedSecretCustodian.cloudAlias(CloudDriveProvider.DRIVE_115), encoded)
    }

    private fun sha256Hex(input: String): String = MessageDigest.getInstance("SHA-256")
        .digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    internal fun parseProvider(raw: String): CloudDriveProvider? = when (raw.trim().lowercase()) {
        "115", "drive_115", "drive115" -> CloudDriveProvider.DRIVE_115
        "123", "drive_123", "drive123" -> CloudDriveProvider.DRIVE_123
        else -> null
    }

    internal fun providerCode(provider: CloudDriveProvider): String = when (provider) {
        CloudDriveProvider.DRIVE_115 -> "115"
        CloudDriveProvider.DRIVE_123 -> "123"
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

private class CloudDriveCapabilityExecutor(
    private val custodian: UnifiedSecretCustodian,
    private val drive115: CloudDrive115,
    private val drive123: CloudDrive123,
    private val now: () -> Instant,
) : CapabilityToolProvider {
    @Volatile
    private var closed = false

    override fun contains(toolName: String): Boolean = toolName in CloudDriveCapabilityBusAdapter.TOOL_NAMES

    override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
        if (closed) return failure("DRIVE_EXECUTOR_CLOSED", "云盘连接执行器已关闭")
        val args = runCatching { JSONObject(toolCall.argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "云盘工具参数必须是 JSON object") }
        return when (toolCall.name) {
            CloudDriveCapabilityBusAdapter.TOOL_STATUS -> executeStatus(args)
            CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER -> executeListFolder(args)
            else -> failure("UNKNOWN_DRIVE_TOOL", "未登记的云盘工具：${toolCall.name}")
        }
    }

    private suspend fun executeStatus(args: JSONObject): AgentToolProtocol.ToolResult = withContext(Dispatchers.IO) {
        val filterRaw = args.optString("provider").trim()
        val targets = if (filterRaw.isBlank()) {
            CloudDriveProvider.entries
        } else {
            val parsed = CloudDriveCapabilityBusAdapter.parseProvider(filterRaw)
                ?: return@withContext failure("UNKNOWN_DRIVE_PROVIDER", "不支持的云盘服务：$filterRaw")
            listOf(parsed)
        }
        val currentNow = now()
        val items = JSONArray()
        targets.forEach { provider ->
            val alias = UnifiedSecretCustodian.cloudAlias(provider)
            val configured = custodian.hasSecret(alias)
            val grant = if (configured) {
                runCatching { CloudDriveCapabilityBusAdapter.readGrant(custodian, provider) }.getOrNull()
            } else null
            val expired = grant != null && !grant.token.expiresAt.isAfter(currentNow)
            val usable = grant != null && (!expired || grant.refreshToken != null)
            items.put(
                JSONObject()
                    .put("provider", CloudDriveCapabilityBusAdapter.providerCode(provider))
                    .put("configured", configured)
                    .put("usable", usable)
                    .put("expired", expired)
                    .put("can_refresh", grant?.refreshToken != null)
                    .put("expires_at_ms", grant?.token?.expiresAt?.toEpochMilli() ?: JSONObject.NULL),
            )
        }
        AgentToolProtocol.ToolResult(
            content = JSONObject()
                .put("ok", true)
                .put("providers", items)
                .toString(),
            sensitive = false,
            boundarySensitive = false,
        )
    }

    private suspend fun executeListFolder(args: JSONObject): AgentToolProtocol.ToolResult {
        val providerRaw = args.optString("provider").trim()
        val provider = CloudDriveCapabilityBusAdapter.parseProvider(providerRaw)
            ?: return failure("UNKNOWN_DRIVE_PROVIDER", "不支持的云盘服务：$providerRaw")
        val folderId = args.optString("folder_id").trim().ifEmpty { "0" }
        val cursor = args.optString("cursor").trim().takeIf(String::isNotEmpty)
        val pageSize = args.optInt("page_size", DEFAULT_PAGE_SIZE).coerceIn(1, 100)
        val grant = withContext(Dispatchers.IO) {
            runCatching { CloudDriveCapabilityBusAdapter.readGrant(custodian, provider) }.getOrNull()
        } ?: return failure("DRIVE_NOT_CONFIGURED", "云盘尚未授权或凭据不可用：${CloudDriveCapabilityBusAdapter.providerCode(provider)}")
        if (!RuntimeInvocationScope.isEgressRecipientCurrent()) {
            return failure("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", "云盘凭据已变化，本次未执行")
        }
        return try {
            val page = when (provider) {
                CloudDriveProvider.DRIVE_115 -> list115(grant, folderId, cursor, pageSize)
                CloudDriveProvider.DRIVE_123 -> drive123.listFolder(grant.token, folderId, cursor, pageSize)
            }
            val entries = JSONArray()
            page.entries.forEach { entry ->
                entries.put(
                    JSONObject()
                        .put("id", entry.id)
                        .put("name", entry.name)
                        .put("is_folder", entry.isFolder)
                        .put("size_bytes", entry.sizeBytes ?: JSONObject.NULL),
                )
            }
            AgentToolProtocol.ToolResult(
                content = JSONObject()
                    .put("ok", true)
                    .put("provider", CloudDriveCapabilityBusAdapter.providerCode(provider))
                    .put("folder_id", folderId)
                    .put("count", page.entries.size)
                    .put("entries", entries)
                    .put("next_cursor", page.nextCursor ?: JSONObject.NULL)
                    .toString(),
                sensitive = true,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (paused: AgentRunPauseException) {
            throw paused
        } catch (protocol: CloudDriveProtocolException) {
            failure("DRIVE_${protocol.kind.name}", "云盘目录读取失败（${protocol.kind.name}）")
        } catch (_: IllegalArgumentException) {
            failure("INVALID_DRIVE_ARGUMENT", "云盘目录 ID 或分页游标参数无效")
        } catch (_: Exception) {
            failure("DRIVE_LIST_FAILED", "云盘目录读取失败，请检查网络连接或重新授权")
        }
    }

    private suspend fun list115(
        grant: StoredCloudDriveGrant,
        folderId: String,
        cursor: String?,
        pageSize: Int,
    ): CloudDrivePage {
        val refresh = grant.refreshToken
        if (refresh == null) {
            return drive115.listFolder(grant.token, folderId, cursor, pageSize)
        }
        if (grant.token.expiresAt.isAfter(now())) {
            try {
                return drive115.listFolder(grant.token, folderId, cursor, pageSize)
            } catch (e: CloudDriveProtocolException) {
                val locallyExpired = e.kind == CloudDriveProtocolException.Kind.AUTHORIZATION &&
                    e.httpStatus == null && e.providerCode == null && !grant.token.expiresAt.isAfter(now())
                val shouldRefresh = locallyExpired || e.httpStatus == 401 || e.providerCode == 40140125L
                if (!shouldRefresh) throw e
            }
        }
        val refreshed = refresh115Serialized(previous = grant)
        return drive115.listFolder(refreshed.token, folderId, cursor, pageSize)
    }

    private suspend fun refresh115Serialized(previous: StoredCloudDriveGrant): StoredCloudDriveGrant =
        CloudDriveCapabilityBusAdapter.refreshMutex(CloudDriveProvider.DRIVE_115).withLock {
            // Double-check after acquiring the per-account mutex so concurrent callers reuse a
            // freshly rotated token instead of double-consuming 115's single-use refresh token.
            val (latest, stableRevision) = withContext(Dispatchers.IO) {
                val stored = CloudDriveCapabilityBusAdapter.readGrant(custodian, CloudDriveProvider.DRIVE_115)
                    ?: throw CloudDriveProtocolException(CloudDriveProtocolException.Kind.AUTHORIZATION)
                val rev = stored.grantRevision?.takeIf(String::isNotBlank)
                    ?: CloudDriveCapabilityBusAdapter.legacyGrantRevision(
                        custodian.a2aSecretStore(),
                        CloudDriveProvider.DRIVE_115,
                    )
                stored to rev
            }
            if (latest.token.accessToken != previous.token.accessToken && latest.token.expiresAt.isAfter(now())) {
                return@withLock latest
            }
            val latestRefresh = latest.refreshToken
                ?: throw CloudDriveProtocolException(CloudDriveProtocolException.Kind.AUTHORIZATION)
            val authorization = CloudDrive115.Authorization(latest.token, latestRefresh)
            val updated = withContext(NonCancellable) {
                drive115.refreshAuthorization(authorization).also { rotated ->
                    withContext(Dispatchers.IO) {
                        CloudDriveCapabilityBusAdapter.persist115Authorization(
                            custodian = custodian,
                            authorization = rotated,
                            preserveGrantRevision = stableRevision,
                        )
                    }
                }
            }
            StoredCloudDriveGrant(
                provider = CloudDriveProvider.DRIVE_115,
                token = updated.token,
                refreshToken = updated.refreshToken,
                grantRevision = stableRevision,
            )
        }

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

    private companion object {
        const val DEFAULT_PAGE_SIZE = 50
    }
}
