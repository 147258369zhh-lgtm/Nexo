package io.github.mangi.nexo.agent.model

import android.content.Context
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.security.SecureRandom
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal data class MagpieAccountEntry(
    val agent: String,
    val providerName: String = "",
    val user: String,
    val uid: String = "",
    val alias: String = "",
    val pin: String = "",
    val plan: String,
    val active: Boolean,
    val enabled: Boolean,
    val lapsed: String,
    val inFlight: Int = 0,
    val cooldownUntil: Long = 0L,
    val supportsCheckin: Boolean = false,
) {
    val displayLabel: String
        get() = alias.ifBlank { user }.ifBlank { providerName.ifBlank { agent } }
}

internal data class MagpieRoutingConfig(
    val strategy: String = STRATEGY_LEAST_INFLIGHT,
    val stickySession: Boolean = true,
    val cooldownSec: Int = 45,
) {
    companion object {
        const val STRATEGY_LEAST_INFLIGHT = "least-inflight"
        const val STRATEGY_ROUND_ROBIN = "round-robin"
        const val STRATEGY_FILL_FIRST = "fill-first"
    }
}

internal data class MagpieQuotaWindow(
    val name: String,
    val used: Double,
    val amount: Double,
    val limit: Double,
    val balance: Double?,
    val unit: String,
    val display: String,
    val resetsAt: String,
    val runsOut: Double,
    val runsOutAt: String,
    val unlimited: Boolean,
    val free: Boolean,
)

internal data class MagpieQuotaCard(
    val provider: String,
    val name: String,
    val user: String,
    val uid: String,
    val alias: String,
    val pin: String,
    val plan: String,
    val balance: String,
    val primaryLabel: String,
    val secondaryLabel: String,
    val windows: List<MagpieQuotaWindow>,
    val error: String,
    val lowWarning: Boolean,
    val inFlight: Int,
    val cooldownUntil: Long,
    val fetchedAtMs: Long,
) {
    val accountDisplayName: String
        get() = alias.ifBlank { user }.ifBlank { name.ifBlank { provider } }
}

internal data class MagpieCheckinRecord(
    val agent: String,
    val providerName: String,
    val user: String,
    val uid: String,
    val alias: String,
    val pin: String,
    val day: String,
    val outcome: String,
    val credit: Double,
    val streak: Int,
    val message: String,
    val updatedAtMs: Long,
    val supported: Boolean,
) {
    val displayLabel: String
        get() = alias.ifBlank { user }.ifBlank { providerName.ifBlank { agent } }
}

internal data class MagpieCheckinSnapshot(
    val day: String,
    val records: List<MagpieCheckinRecord>,
)

internal data class MagpieSignInSessionState(
    val id: String,
    val agent: String,
    val url: String,
    val code: String,
    val state: String,
    val pasteCallback: Boolean,
    val user: String,
    val plan: String,
    val error: String,
)

internal data class MagpiePresetRegion(
    val id: String,
    val name: String,
    val chatUrl: String,
    val responsesUrl: String,
    val anthropicUrl: String,
)

internal data class MagpiePresetEntry(
    val id: String,
    val name: String,
    val shortName: String,
    val icon: String,
    val kind: String,
    val regionGroup: String,
    val note: String,
    val regionLabel: String,
    val noKey: Boolean,
    val website: String,
    val keysUrl: String,
    val regions: List<MagpiePresetRegion>,
)

internal data class MagpieProviderEntry(
    val id: String,
    val name: String,
    val preset: String,
    val region: String,
    val enabled: Boolean,
    val keyCount: Int,
    val keyPreview: String,
    val chatUrl: String,
    val responsesUrl: String,
    val anthropicUrl: String,
)

/**
 * Long-lived app-private Magpie daemon hosting upstream multi-account OAuth login pools and
 * full OpenAI/Responses/Anthropic gateway translation behind loopback authentication.
 */
internal object EmbeddedMagpieDaemon {
    internal class Session(val port: Int, val capability: String) {
        val baseUrl: String get() = "http://127.0.0.1:$port/v1"
        val chatUrl: String get() = "http://127.0.0.1:$port/v1/chat/completions"
        val modelsUrl: String get() = "http://127.0.0.1:$port/v1/models"
    }

    private val lock = Any()
    private val random = SecureRandom()
    private val hexDigits = "0123456789abcdef"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    @Volatile
    private var activeProcess: Process? = null

    @Volatile
    private var activeSession: Session? = null

    private val controlClient: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .connectionPool(ConnectionPool(2, 30, TimeUnit.SECONDS))
        .build()

    private fun controlClient(session: Session): OkHttpClient =
        ModelHttpTransport.loopback(controlClient.newBuilder(), "127.0.0.1", session.port).build()

    fun modelHttpClient(purpose: ProviderRequestPurpose, session: Session): OkHttpClient =
        ModelHttpTransport.loopback(AgentHttpClient.modelClient(purpose).newBuilder(), "127.0.0.1", session.port)
            .retryOnConnectionFailure(false)
            .build()

    fun ensureRunning(context: Context = SettingsDataStore.applicationContext()): Session {
        activeSession?.let { current ->
            if (activeProcess?.isAlive == true && checkHealth(current)) return current
        }
        synchronized(lock) {
            activeSession?.let { current ->
                if (activeProcess?.isAlive == true && checkHealth(current)) return current
            }
            stopLocked()
            val binary = File(context.applicationInfo.nativeLibraryDir, "libnexo_magpie_exec.so")
            if (!binary.isFile || !binary.canExecute()) {
                throw AgentModelFailure("EMBEDDED_MAGPIE_UNAVAILABLE", false, "当前安装包缺少可执行的网关内核。")
            }
            val magpieHome = context.filesDir.resolve("magpie").apply { mkdirs() }
            val magpieCache = context.cacheDir.resolve("magpie-daemon-cache").apply { mkdirs() }
            val proxyUrl = LocalAndroidConnectProxy.proxyUrl()
            val capability = randomCapability()
            val process = try {
                ProcessBuilder(binary.absolutePath)
                    .directory(magpieHome)
                    .redirectError(File("/dev/null"))
                    .apply {
                        environment().apply {
                            clear()
                            put("HOME", magpieHome.absolutePath)
                            put("XDG_CONFIG_HOME", magpieHome.absolutePath)
                            put("XDG_CACHE_HOME", magpieCache.absolutePath)
                            put("TMPDIR", magpieCache.absolutePath)
                            put("NEXO_MAGPIE_DAEMON", "1")
                        }
                    }
                    .start()
            } catch (_: IOException) {
                throw AgentModelFailure("EMBEDDED_MAGPIE_UNAVAILABLE", false, "无法启动网关守护进程。")
            }
            val handshakeTask = FutureTask {
                val payload = JSONObject()
                    .put("capability", capability)
                    .put("proxy", proxyUrl)
                process.outputStream.write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
                EmbeddedMagpieProcess.readHandshake(process.inputStream)
            }
            Thread(handshakeTask, "nexo-magpie-daemon-start").apply { isDaemon = true }.start()
            val line = try {
                handshakeTask.get(10, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                process.destroyForcibly()
                throw AgentModelFailure("EMBEDDED_MAGPIE_UNAVAILABLE", false, "账号网关启动超时。")
            } catch (_: ExecutionException) {
                process.destroyForcibly()
                throw AgentModelFailure("EMBEDDED_MAGPIE_UNAVAILABLE", false, "账号网关启动失败或提前退出。")
            } finally {
                handshakeTask.cancel(true)
            }
            val port = EmbeddedMagpieConnection.daemonPortFromHandshake(line) ?: run {
                process.destroyForcibly()
                throw AgentModelFailure("EMBEDDED_MAGPIE_UNAVAILABLE", false, "账号网关握手格式无效。")
            }
            val session = Session(port, capability)
            activeProcess = process
            activeSession = session
            return session
        }
    }

    suspend fun health(): Boolean = withContext(Dispatchers.IO) {
        val session = activeSession ?: return@withContext false
        activeProcess?.isAlive == true && checkHealth(session)
    }

    suspend fun listAccounts(): List<MagpieAccountEntry> = withContext(Dispatchers.IO) {
        val json = getJson("/nexo-magpie/accounts")
        val array = json.optJSONArray("accounts") ?: JSONArray()
        buildList {
            for (i in 0 until array.length()) {
                val row = array.optJSONObject(i) ?: continue
                add(
                    MagpieAccountEntry(
                        agent = row.optString("agent"),
                        providerName = row.optString("providerName"),
                        user = row.optString("user"),
                        uid = row.optString("uid"),
                        alias = row.optString("alias"),
                        pin = row.optString("pin"),
                        plan = row.optString("plan"),
                        active = row.optBoolean("active", false),
                        enabled = row.optBoolean("on", true),
                        lapsed = row.optString("lapsed"),
                        inFlight = row.optInt("inFlight", 0),
                        cooldownUntil = row.optLong("cooldownUntil", 0L),
                        supportsCheckin = row.optBoolean("supportsCheckin", false),
                    ),
                )
            }
        }
    }

    suspend fun startSignIn(agent: String, site: String = ""): MagpieSignInSessionState = withContext(Dispatchers.IO) {
        val body = JSONObject().put("agent", agent).apply {
            if (site.isNotBlank()) put("site", site)
        }
        parseSignInState(postJson("/nexo-magpie/signin/start", body))
    }

    suspend fun pollSignIn(id: String): MagpieSignInSessionState = withContext(Dispatchers.IO) {
        val encoded = java.net.URLEncoder.encode(id, "UTF-8")
        parseSignInState(getJson("/nexo-magpie/signin/status?id=$encoded"))
    }

    suspend fun submitSignInCallback(id: String, rawUrl: String) = withContext(Dispatchers.IO) {
        postJson("/nexo-magpie/signin/callback", JSONObject().put("id", id).put("raw", rawUrl.trim()))
        Unit
    }

    suspend fun cancelSignIn(id: String) = withContext(Dispatchers.IO) {
        runCatching { postJson("/nexo-magpie/signin/cancel", JSONObject().put("id", id)) }
        Unit
    }

    suspend fun setAccountEnabled(agent: String, user: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        postJson(
            "/nexo-magpie/accounts/toggle",
            JSONObject().put("agent", agent).put("user", user).put("on", enabled),
        )
        Unit
    }

    suspend fun forgetAccount(agent: String, user: String) = withContext(Dispatchers.IO) {
        postJson(
            "/nexo-magpie/accounts/forget",
            JSONObject().put("agent", agent).put("user", user),
        )
        Unit
    }

    suspend fun setAccountAlias(agent: String, uid: String, user: String, alias: String) = withContext(Dispatchers.IO) {
        postJson(
            "/nexo-magpie/accounts/alias",
            JSONObject()
                .put("agent", agent)
                .put("uid", uid)
                .put("user", user)
                .put("alias", alias.trim()),
        )
        Unit
    }

    suspend fun getRoutingConfig(): MagpieRoutingConfig = withContext(Dispatchers.IO) {
        parseRoutingConfig(getJson("/nexo-magpie/routing"))
    }

    suspend fun setRoutingConfig(config: MagpieRoutingConfig): MagpieRoutingConfig = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("strategy", config.strategy)
            .put("stickySession", config.stickySession)
            .put("cooldownSec", config.cooldownSec)
        parseRoutingConfig(postJson("/nexo-magpie/routing", payload))
    }

    suspend fun fetchQuotas(refresh: Boolean = false): List<MagpieQuotaCard> = withContext(Dispatchers.IO) {
        val path = if (refresh) "/nexo-magpie/quotas?refresh=1" else "/nexo-magpie/quotas"
        parseQuotaCards(getJson(path).optJSONArray("quotas"))
    }

    suspend fun getCheckinStatus(): MagpieCheckinSnapshot = withContext(Dispatchers.IO) {
        val json = getJson("/nexo-magpie/checkin/status")
        MagpieCheckinSnapshot(
            day = json.optString("day"),
            records = parseCheckinRecords(json.optJSONArray("checkins")),
        )
    }

    suspend fun runCheckins(
        agent: String = "",
        user: String = "",
        force: Boolean = false,
        includeGrowthTasks: Boolean = false,
    ): MagpieCheckinSnapshot = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("agent", agent.trim())
            .put("user", user.trim())
            .put("force", force)
            .put("includeGrowthTasks", includeGrowthTasks)
        val json = postJson("/nexo-magpie/checkin/run", payload, readTimeoutSec = 65L)
        MagpieCheckinSnapshot(
            day = json.optString("day"),
            records = parseCheckinRecords(json.optJSONArray("results")),
        )
    }

    suspend fun runQuotaAction(
        provider: String,
        action: String = "checkin",
        user: String = "",
        includeGrowthTasks: Boolean = false,
    ): List<MagpieCheckinRecord> = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("provider", provider.trim())
            .put("action", action.trim())
            .put("user", user.trim())
            .put("includeGrowthTasks", includeGrowthTasks)
        val json = postJson("/nexo-magpie/quota-action", payload, readTimeoutSec = 45L)
        parseCheckinRecords(json.optJSONArray("results"))
    }

    suspend fun listPresets(): List<MagpiePresetEntry> = withContext(Dispatchers.IO) {
        val json = getJson("/nexo-magpie/presets")
        val array = json.optJSONArray("presets") ?: JSONArray()
        buildList {
            for (i in 0 until array.length()) {
                val row = array.optJSONObject(i) ?: continue
                val regionsJson = row.optJSONArray("regions") ?: JSONArray()
                val regions = buildList {
                    for (j in 0 until regionsJson.length()) {
                        val reg = regionsJson.optJSONObject(j) ?: continue
                        add(
                            MagpiePresetRegion(
                                id = reg.optString("id"),
                                name = reg.optString("name"),
                                chatUrl = reg.optString("chat"),
                                responsesUrl = reg.optString("responses"),
                                anthropicUrl = reg.optString("anthropic"),
                            ),
                        )
                    }
                }
                add(
                    MagpiePresetEntry(
                        id = row.optString("id"),
                        name = row.optString("name"),
                        shortName = row.optString("short"),
                        icon = row.optString("icon"),
                        kind = row.optString("kind"),
                        regionGroup = row.optString("regionGroup", "global"),
                        note = row.optString("note"),
                        regionLabel = row.optString("regionLabel"),
                        noKey = row.optBoolean("noKey", false),
                        website = row.optString("website"),
                        keysUrl = row.optString("keysUrl"),
                        regions = regions,
                    ),
                )
            }
        }
    }

    suspend fun listProviders(): List<MagpieProviderEntry> = withContext(Dispatchers.IO) {
        val json = getJson("/nexo-magpie/providers")
        val array = json.optJSONArray("providers") ?: JSONArray()
        buildList {
            for (i in 0 until array.length()) {
                val row = array.optJSONObject(i) ?: continue
                add(
                    MagpieProviderEntry(
                        id = row.optString("id"),
                        name = row.optString("name"),
                        preset = row.optString("preset"),
                        region = row.optString("region"),
                        enabled = row.optBoolean("enabled", true),
                        keyCount = row.optInt("keyCount", 0),
                        keyPreview = row.optString("keyPreview"),
                        chatUrl = row.optString("chat"),
                        responsesUrl = row.optString("responses"),
                        anthropicUrl = row.optString("anthropic"),
                    ),
                )
            }
        }
    }

    suspend fun addPresetProvider(
        preset: String,
        region: String = "",
        name: String = "",
        apiKey: String = "",
        baseUrl: String = "",
        baseApi: String = "chat",
    ): String = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("preset", preset)
            .put("region", region)
            .put("name", name)
            .put("apiKey", apiKey)
            .put("baseUrl", baseUrl)
            .put("baseApi", baseApi)
        postJson("/nexo-magpie/providers/add", payload).optString("id")
    }

    suspend fun setProviderEnabled(id: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        postJson(
            "/nexo-magpie/providers/toggle",
            JSONObject().put("id", id).put("on", enabled),
        )
        Unit
    }

    suspend fun removeProvider(id: String) = withContext(Dispatchers.IO) {
        postJson(
            "/nexo-magpie/providers/remove",
            JSONObject().put("id", id),
        )
        Unit
    }

    suspend fun restart(context: Context = SettingsDataStore.applicationContext()): Session = withContext(Dispatchers.IO) {
        stop()
        ensureRunning(context)
    }

    suspend fun fetchModels(): List<String> = withContext(Dispatchers.IO) {
        val json = getJson("/v1/models")
        val array = json.optJSONArray("data") ?: JSONArray()
        buildList {
            for (i in 0 until array.length()) {
                val id = array.optJSONObject(i)?.optString("id")?.trim().orEmpty()
                if (id.isNotEmpty()) add(id)
            }
        }.distinct()
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun stopLocked() {
        val old = activeProcess
        activeProcess = null
        activeSession = null
        if (old != null) {
            runCatching { old.outputStream.close() }
            old.destroyForcibly()
        }
    }

    private fun checkHealth(session: Session): Boolean = runCatching {
        val req = Request.Builder()
            .url("http://127.0.0.1:${session.port}/nexo-magpie/health")
            .header("Authorization", "Bearer ${session.capability}")
            .get()
            .build()
        controlClient(session).newCall(req).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    private fun getJson(path: String): JSONObject {
        val session = ensureRunning()
        val req = Request.Builder()
            .url("http://127.0.0.1:${session.port}$path")
            .header("Authorization", "Bearer ${session.capability}")
            .header("Accept", "application/json")
            .get()
            .build()
        return executeControlJson(session, req)
    }

    private fun postJson(path: String, payload: JSONObject, readTimeoutSec: Long = 25L): JSONObject {
        val session = ensureRunning()
        val req = Request.Builder()
            .url("http://127.0.0.1:${session.port}$path")
            .header("Authorization", "Bearer ${session.capability}")
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        return executeControlJson(session, req, readTimeoutSec)
    }

    private fun executeControlJson(session: Session, request: Request, readTimeoutSec: Long = 25L): JSONObject {
        val client = if (readTimeoutSec == 25L) {
            controlClient(session)
        } else {
            controlClient(session).newBuilder().readTimeout(readTimeoutSec, TimeUnit.SECONDS).build()
        }
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            val json = runCatching { JSONObject(raw) }.getOrNull()
            if (!response.isSuccessful) {
                val err = json?.optString("error")?.takeIf(String::isNotBlank)
                    ?: raw.take(200).ifBlank { "HTTP ${response.code}" }
                throw IllegalStateException(err)
            }
            return json ?: JSONObject()
        }
    }

    private fun parseRoutingConfig(json: JSONObject): MagpieRoutingConfig = MagpieRoutingConfig(
        strategy = json.optString("strategy").ifBlank { MagpieRoutingConfig.STRATEGY_LEAST_INFLIGHT },
        stickySession = json.optBoolean("stickySession", true),
        cooldownSec = json.optInt("cooldownSec", 45).coerceIn(5, 600),
    )

    private fun parseQuotaCards(array: JSONArray?): List<MagpieQuotaCard> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val row = array.optJSONObject(i) ?: continue
                val windowsArr = row.optJSONArray("windows")
                val windows = buildList {
                    if (windowsArr != null) {
                        for (j in 0 until windowsArr.length()) {
                            val w = windowsArr.optJSONObject(j) ?: continue
                            val balanceVal = if (w.has("balance") && !w.isNull("balance")) w.optDouble("balance") else null
                            add(
                                MagpieQuotaWindow(
                                    name = w.optString("name"),
                                    used = w.optDouble("used", 0.0),
                                    amount = w.optDouble("amount", 0.0),
                                    limit = w.optDouble("limit", 0.0),
                                    balance = balanceVal?.takeIf { !it.isNaN() },
                                    unit = w.optString("unit"),
                                    display = w.optString("display"),
                                    resetsAt = w.optString("resetsAt"),
                                    runsOut = w.optDouble("runsOut", 0.0),
                                    runsOutAt = w.optString("runsOutAt"),
                                    unlimited = w.optBoolean("unlimited", false),
                                    free = w.optBoolean("free", false),
                                ),
                            )
                        }
                    }
                }
                add(
                    MagpieQuotaCard(
                        provider = row.optString("provider"),
                        name = row.optString("name"),
                        user = row.optString("user"),
                        uid = row.optString("uid"),
                        alias = row.optString("alias"),
                        pin = row.optString("pin"),
                        plan = row.optString("plan"),
                        balance = row.optString("balance"),
                        primaryLabel = row.optString("primaryLabel"),
                        secondaryLabel = row.optString("secondaryLabel"),
                        windows = windows,
                        error = row.optString("error"),
                        lowWarning = row.optBoolean("lowWarning", false),
                        inFlight = row.optInt("inFlight", 0),
                        cooldownUntil = row.optLong("cooldownUntil", 0L),
                        fetchedAtMs = row.optLong("fetchedAtMs", 0L),
                    ),
                )
            }
        }
    }

    private fun parseCheckinRecords(array: JSONArray?): List<MagpieCheckinRecord> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val row = array.optJSONObject(i) ?: continue
                add(
                    MagpieCheckinRecord(
                        agent = row.optString("agent"),
                        providerName = row.optString("providerName"),
                        user = row.optString("user"),
                        uid = row.optString("uid"),
                        alias = row.optString("alias"),
                        pin = row.optString("pin"),
                        day = row.optString("day"),
                        outcome = row.optString("outcome"),
                        credit = row.optDouble("credit", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                        streak = row.optInt("streak", 0),
                        message = row.optString("message"),
                        updatedAtMs = row.optLong("updatedAtMs", 0L),
                        supported = row.optBoolean("supported", false),
                    ),
                )
            }
        }
    }

    private fun parseSignInState(json: JSONObject): MagpieSignInSessionState = MagpieSignInSessionState(
        id = json.optString("id"),
        agent = json.optString("agent"),
        url = json.optString("url"),
        code = json.optString("code"),
        state = json.optString("state"),
        pasteCallback = json.optBoolean("pasteCallback", false),
        user = json.optString("user"),
        plan = json.optString("plan"),
        error = json.optString("error"),
    )

    private fun randomCapability(): String = buildString(64) {
        for (byte in ByteArray(32).also(random::nextBytes)) {
            append(hexDigits[(byte.toInt() ushr 4) and 15])
            append(hexDigits[byte.toInt() and 15])
        }
    }
}
