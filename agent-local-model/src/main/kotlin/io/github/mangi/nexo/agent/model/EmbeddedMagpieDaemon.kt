package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.network.DaemonIdleTimeout
import io.github.mangi.nexo.agent.network.GoProcessEnvironment
import io.github.mangi.nexo.agent.network.NexoHttpClient
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import android.content.Context
import io.github.mangi.nexo.core.TinkAliasStore
import java.util.Base64
import io.github.mangi.nexo.agent.capability.guardSingleHttpDispatch
import io.github.mangi.nexo.agent.capability.withSingleHttpDispatch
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Long-lived app-private Magpie daemon hosting upstream multi-account OAuth login pools and
 * full OpenAI/Responses/Anthropic gateway translation behind loopback authentication.
 */
object EmbeddedMagpieDaemon {
    @Volatile private var app: Context? = null

    fun initialize(context: Context) {
        app = context.applicationContext
    }

    internal fun applicationContext(): Context = checkNotNull(app) { "Gateway not initialized" }

    class Session internal constructor(val port: Int, val capability: String) {
        val baseUrl: String get() = "http://127.0.0.1:$port/v1"
        val chatUrl: String get() = "http://127.0.0.1:$port/v1/chat/completions"
        val modelsUrl: String get() = "http://127.0.0.1:$port/v1/models"
    }

    private val lock = Any()
    // The native sign-in session is valid for 15 minutes. Do not expire it mid-login.
    private val idle = DaemonIdleTimeout(lock, TimeUnit.MINUTES.toMillis(16), ::stopLocked)
    private val random = SecureRandom()
    private val hexDigits = "0123456789abcdef"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    @Volatile
    private var activeProcess: Process? = null

    @Volatile
    private var activeSession: Session? = null

    @Volatile
    private var accountSnapshot: List<MagpieAccountEntry>? = null

    fun cachedAccounts(): List<MagpieAccountEntry>? = accountSnapshot

    private val controlClient: OkHttpClient by lazy { NexoHttpClient.base.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .guardSingleHttpDispatch()
        .followRedirects(false)
        .build()
    }

    private fun leased(builder: OkHttpClient.Builder, session: Session): OkHttpClient =
        NexoHttpClient.withLease(builder) {
            synchronized(lock) { if (session === activeSession) idle.acquire() else null }
        }.build()

    private fun controlClient(session: Session): OkHttpClient =
        ModelHttpTransport.loopback(controlClient.newBuilder(), "127.0.0.1", session.port).build()

    fun modelHttpClient(purpose: ProviderRequestPurpose, session: Session): OkHttpClient =
        leased(
            ModelHttpTransport.loopback(AgentHttpClient.modelClient(purpose).newBuilder(), "127.0.0.1", session.port)
                .retryOnConnectionFailure(false)
                .addInterceptor(MagpiePrivacy.interceptor),
            session,
        )

    fun ensureRunning(context: Context = applicationContext()): Session {
        synchronized(lock) {
            RunExecutionScope.current()?.throwIfStopped()
            activeSession?.let { current ->
                if (activeProcess?.isAlive == true) {
                    // Keep the session alive across client construction. A health probe here
                    // would serialize all requests and could kill unrelated active streams.
                    idle.acquire().close()
                    return current
                }
            }
            stopLocked()
            val binary = File(context.applicationInfo.nativeLibraryDir, "libnexo_magpie_exec.so")
            if (!binary.isFile || !binary.canExecute()) {
                throw AgentModelFailure("EMBEDDED_MAGPIE_UNAVAILABLE", false, "当前安装包缺少可执行的网关内核。")
            }
            val magpieHome = context.filesDir.resolve("magpie").apply { mkdirs() }
            val magpieCache = context.cacheDir.resolve("magpie-daemon-cache").apply { mkdirs() }
            val store = TinkAliasStore(context, "nexo_magpie_secrets")
            val keyAlias = "credential_dek"
            val credentialKey = store.load(keyAlias) ?: run {
                val encrypted = magpieHome.walkTopDown().filter { it.isFile }.any { file ->
                    file.inputStream().use { input ->
                        val marker = ByteArray(19)
                        input.read(marker) == marker.size && marker.contentEquals("NEXO-MAGPIE-AEAD-1\n".toByteArray())
                    }
                }
                check(!encrypted) { "网关凭据密钥缺失" }
                val generated = Base64.getEncoder().encodeToString(ByteArray(32).also(random::nextBytes))
                store.saveReplacing(keyAlias, generated, null)
                check(store.load(keyAlias) == generated) { "网关凭据密钥保存校验失败" }
                generated
            }
            require(Base64.getDecoder().decode(credentialKey).size == 32)
            val proxyUrl = LocalAndroidConnectProxy.proxyUrl()
            val capability = randomCapability()
            val process = try {
                ProcessBuilder(binary.absolutePath)
                    .directory(magpieHome)
                    .redirectError(File("/dev/null"))
                    .apply {
                        environment().apply {
                            clear()
                            GoProcessEnvironment.applyTo(this)
                            put("HOME", magpieHome.absolutePath)
                            put("XDG_CONFIG_HOME", magpieHome.absolutePath)
                            put("XDG_CACHE_HOME", magpieCache.absolutePath)
                            put("TMPDIR", magpieCache.absolutePath)
                            put("NEXO_MAGPIE_DAEMON", "1")
                            put("TZ", java.util.TimeZone.getDefault().id)
                        }
                    }
                    .start()
            } catch (failure: Exception) {
                LocalAndroidConnectProxy.stop()
                if (failure !is IOException && failure !is SecurityException) throw failure
                throw AgentModelFailure("EMBEDDED_MAGPIE_UNAVAILABLE", false, "无法启动网关守护进程。")
            }
            var adopted = false
            val owner = RunExecutionScope.current()
            var cancellation: AutoCloseable? = null
            try {
                cancellation = owner?.registerCancel { process.destroyForcibly() }
                owner?.throwIfStopped()
                val handshakeTask = FutureTask {
                    val payload = JSONObject()
                        .put("capability", capability)
                        .put("redactionKey", MagpiePrivacy.startupKeyIfEnabled(context))
                        .put("credentialKey", credentialKey)
                        .put("proxy", proxyUrl)
                    process.outputStream.write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
                    process.outputStream.flush()
                    EmbeddedMagpieProcess.readHandshake(process.inputStream)
                }
                Thread(handshakeTask, "nexo-magpie-daemon-start").apply { isDaemon = true }.start()
                val line = try {
                    handshakeTask.get(10, TimeUnit.SECONDS)
                } catch (_: TimeoutException) {
                    throw AgentModelFailure("EMBEDDED_MAGPIE_UNAVAILABLE", false, "账号网关启动超时。")
                } catch (_: ExecutionException) {
                    throw AgentModelFailure("EMBEDDED_MAGPIE_UNAVAILABLE", false, "账号网关启动失败或提前退出。")
                } finally {
                    handshakeTask.cancel(true)
                }
                cancellation?.close()
                cancellation = null
                owner?.throwIfStopped()
                val port = EmbeddedMagpieConnection.daemonPortFromHandshake(line) ?: run {
                    throw AgentModelFailure("EMBEDDED_MAGPIE_UNAVAILABLE", false, "账号网关握手格式无效。")
                }
                val session = Session(port, capability)
                activeProcess = process
                activeSession = session
                idle.start()
                adopted = true
                return session
            } finally {
                cancellation?.close()
                if (!adopted) {
                    terminateGateway(process)
                    LocalAndroidConnectProxy.stop()
                    owner?.throwIfStopped()
                }
            }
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
                        routingOrder = if (row.has("routingOrder")) row.optInt("routingOrder") else null,
                        routingSticky = row.optBoolean("routingSticky", false),
                        routingStrategy = row.optString("routingStrategy", MagpieRoutingConfig.STRATEGY_LEAST_INFLIGHT),
                    ),
                )
            }
        }.also { accountSnapshot = it }
    }

    suspend fun startSignIn(agent: String, site: String = ""): MagpieSignInSessionState = withContext(Dispatchers.IO) {
        accountSnapshot = null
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
        val session = activeSession ?: return@withContext
        try {
            postJson("/nexo-magpie/signin/cancel", JSONObject().put("id", id), session = session)
        } catch (_: IOException) {
            // The daemon can already have exited when the owning login window closes.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
        }
        Unit
    }

    suspend fun setAccountEnabled(agent: String, user: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        postJson(
            "/nexo-magpie/accounts/toggle",
            JSONObject().put("agent", agent).put("user", user).put("on", enabled),
        )
        accountSnapshot = null
        Unit
    }

    suspend fun forgetAccount(agent: String, user: String) = withContext(Dispatchers.IO) {
        postJson(
            "/nexo-magpie/accounts/forget",
            JSONObject().put("agent", agent).put("user", user),
        )
        accountSnapshot = null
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
        accountSnapshot = null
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
        parseRoutingConfig(postJson("/nexo-magpie/routing", payload)).also { accountSnapshot = null }
    }

    suspend fun fetchQuotas(refresh: Boolean = false): List<MagpieQuotaCard> = withContext(Dispatchers.IO) {
        val path = if (refresh) "/nexo-magpie/quotas?refresh=1" else "/nexo-magpie/quotas"
        parseMagpieQuotaCards(getJson(path).optJSONArray("quotas"))
    }

    suspend fun getCheckinSettings(): MagpieCheckinSettings = withContext(Dispatchers.IO) {
        parseCheckinSettings(getJson("/nexo-magpie/checkin/settings"))
    }

    suspend fun setCheckinEnabled(agent: String, user: String = "", enabled: Boolean): MagpieCheckinSettings =
        withContext(Dispatchers.IO) {
            val payload = JSONObject()
                .put("agent", agent.trim())
                .put("user", user.trim())
                .put("enabled", enabled)
            parseCheckinSettings(postJson("/nexo-magpie/checkin/settings", payload))
        }

    private fun parseCheckinSettings(json: JSONObject): MagpieCheckinSettings {
        fun readMap(name: String): Map<String, Boolean> {
            val values = json.optJSONObject(name) ?: return emptyMap()
            return values.keys().asSequence().associateWith { values.optBoolean(it, true) }
        }
        return MagpieCheckinSettings(readMap("platforms"), readMap("accounts"))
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

    suspend fun restart(context: Context = applicationContext()): Session = withContext(Dispatchers.IO) {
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

    internal fun updatePrivacySetting(update: () -> Boolean) {
        synchronized(lock) {
            if (update()) stopLocked()
        }
    }

    private fun stopLocked() {
        val old = activeProcess
        activeProcess = null
        activeSession = null
        accountSnapshot = null
        idle.stop()
        if (old != null) {
            terminateGateway(old)
            LocalAndroidConnectProxy.stop()
        }
    }

    private fun checkHealth(session: Session): Boolean = try {
        val req = Request.Builder()
            .url("http://127.0.0.1:${session.port}/nexo-magpie/health")
            .header("Authorization", "Bearer ${session.capability}")
            .get()
            .build()
        leased(controlClient(session).newBuilder(), session).newCall(req).execute().use { it.isSuccessful }
    } catch (_: IOException) {
        RunExecutionScope.current()?.throwIfStopped()
        false
    }

    private suspend fun getJson(path: String): JSONObject {
        val session = ensureRunning()
        val req = Request.Builder()
            .url("http://127.0.0.1:${session.port}$path")
            .header("Authorization", "Bearer ${session.capability}")
            .header("Accept", "application/json")
            .get()
            .build()
        return executeControlJson(session, req)
    }

    private suspend fun postJson(
        path: String,
        payload: JSONObject,
        readTimeoutSec: Long = 25L,
        session: Session = ensureRunning(),
    ): JSONObject {
        val req = Request.Builder()
            .url("http://127.0.0.1:${session.port}$path")
            .header("Authorization", "Bearer ${session.capability}")
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        return executeControlJson(session, req.withSingleHttpDispatch(), readTimeoutSec)
    }

    private suspend fun executeControlJson(session: Session, request: Request, readTimeoutSec: Long = 25L): JSONObject {
        val client = if (readTimeoutSec == 25L) {
            controlClient(session)
        } else {
            controlClient(session).newBuilder().readTimeout(readTimeoutSec, TimeUnit.SECONDS).build()
        }
        return executeGatewayControl(leased(client.newBuilder(), session).newCall(request))
    }

    private fun parseRoutingConfig(json: JSONObject): MagpieRoutingConfig = MagpieRoutingConfig(
        strategy = json.optString("strategy").ifBlank { MagpieRoutingConfig.STRATEGY_LEAST_INFLIGHT },
        stickySession = json.optBoolean("stickySession", true),
        cooldownSec = json.optInt("cooldownSec", 45).coerceIn(5, 600),
    )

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
