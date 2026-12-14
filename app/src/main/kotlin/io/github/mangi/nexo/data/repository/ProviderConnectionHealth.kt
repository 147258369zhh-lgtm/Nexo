package io.github.mangi.nexo.data.repository

import android.content.Context
import android.content.SharedPreferences
import io.github.mangi.nexo.agent.model.*
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.ProviderAuthException
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderCredentialBinding
import io.github.mangi.nexo.data.model.ProviderEndpoint
import io.github.mangi.nexo.data.model.chatSelectionIssue
import io.github.mangi.nexo.data.model.isChatModel
import io.github.mangi.nexo.data.model.ProviderSetting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal enum class ProviderHealthState { HEALTHY, CATALOG_AVAILABLE, FAILED }

internal data class ProviderHealthRecord(
    val state: ProviderHealthState,
    val modelId: String,
    val checkedAt: Long,
    val message: String = "",
)

internal data class ModelHealthKey(val providerId: String, val modelId: String) {
    fun storageKey() = "model.${providerId.length}:$providerId$modelId"
}

internal data class ModelHealthRecord(
    val wireModelId: String,
    val verified: Boolean,
    val checkedAt: Long,
    val message: String,
)

internal data class ProviderProbeResult(val modelId: String, val message: String)

internal data class ModelProbeTarget(val provider: ProviderSetting, val model: Model)

internal fun providerSingleProbeTargets(provider: ProviderSetting): List<Model> =
    provider.models.asSequence()
        .filter(Model::isEnabled)
        .filterNot { it.source == ModelSource.LOCAL }
        .filter(Model::isChatModel)
        .sortedBy(Model::sortOrder)
        .toList()

internal fun providerModelProbeTargets(providers: List<ProviderSetting>): List<ModelProbeTarget> =
    providers.asSequence()
        .filter(ProviderSetting::isEnabled)
        .filterNot { ProviderEndpoint.isLocalOrPrivate(it.baseUrl) }
        .sortedBy(ProviderSetting::sortOrder)
        .flatMap { provider ->
            provider.models.asSequence()
                .filter(Model::isEnabled)
                .filterNot { it.source == ModelSource.LOCAL }
                .filter(Model::isChatModel)
                .sortedBy(Model::sortOrder)
                .map { model -> ModelProbeTarget(provider, model) }
        }
        .toList()

/** Catalog and model evidence are independent; fetching a catalog cannot verify a model. */
internal object ProviderConnectionHealthStore {
    private const val PREFS = "provider_connection_health"
    private const val PREFIX = "health."
    private val lock = Any()
    private var appContext: Context? = null
    private val mutableRecords = MutableStateFlow<Map<String, ProviderHealthRecord>>(emptyMap())
    val records: StateFlow<Map<String, ProviderHealthRecord>> = mutableRecords.asStateFlow()
    private val mutableModelRecords = MutableStateFlow<Map<ModelHealthKey, ModelHealthRecord>>(emptyMap())
    val modelRecords: StateFlow<Map<ModelHealthKey, ModelHealthRecord>> = mutableModelRecords.asStateFlow()

    fun observe(context: Context): StateFlow<Map<String, ProviderHealthRecord>> {
        val app = context.applicationContext
        synchronized(lock) { loadLocked(app) }
        return records
    }

    fun recordCatalogSuccess(context: Context, providerId: String) = recordCatalog(
        context, providerId, ProviderHealthState.CATALOG_AVAILABLE, "模型目录可访问",
    )

    fun recordCatalogFailure(context: Context, providerId: String, message: String = "模型目录检测失败") = recordCatalog(
        context, providerId, ProviderHealthState.FAILED, message,
    )

    fun clear(context: Context, providerId: String) = synchronized(lock) {
        val app = context.applicationContext
        loadLocked(app)
        val editor = prefs(app).edit().remove(PREFIX + providerId)
        val remaining = mutableModelRecords.value.filterKeys { key ->
            (key.providerId != providerId).also { keep -> if (!keep) editor.remove(key.storageKey()) }
        }
        editor.apply()
        mutableRecords.value = mutableRecords.value - providerId
        mutableModelRecords.value = remaining
    }

    fun clearModel(context: Context, providerId: String, modelId: String) = synchronized(lock) {
        val app = context.applicationContext
        loadLocked(app)
        val key = ModelHealthKey(providerId, modelId)
        prefs(app).edit().remove(key.storageKey()).apply()
        mutableModelRecords.value = mutableModelRecords.value - key
    }

    /** Only callers with a completed explicit probe (or real invocation) may write model evidence. */
    fun recordModel(context: Context, providerId: String, model: Model, verified: Boolean, message: String) {
        if (providerId.isBlank() || model.id.isBlank()) return
        synchronized(lock) {
            val app = context.applicationContext
            loadLocked(app)
            val key = ModelHealthKey(providerId, model.id)
            val value = ModelHealthRecord(model.modelId, verified, System.currentTimeMillis(), message)
            val json = JSONObject().put("providerId", providerId).put("id", model.id)
                .put("wireModelId", model.modelId).put("verified", verified)
                .put("checkedAt", value.checkedAt).put("message", message)
            prefs(app).edit().putString(key.storageKey(), json.toString()).apply()
            mutableModelRecords.value = mutableModelRecords.value + (key to value)
        }
    }

    private fun recordCatalog(context: Context, providerId: String, state: ProviderHealthState, message: String) {
        if (providerId.isBlank()) return
        synchronized(lock) {
            val app = context.applicationContext
            loadLocked(app)
            val value = ProviderHealthRecord(state, "", System.currentTimeMillis(), message)
            val json = JSONObject().put("state", state.name).put("modelId", "")
                .put("checkedAt", value.checkedAt).put("message", message)
            prefs(app).edit().putString(PREFIX + providerId, json.toString()).apply()
            mutableRecords.value = mutableRecords.value + (providerId to value)
        }
    }

    private fun loadLocked(app: Context) {
        if (appContext === app) return
        appContext = app
        val catalog = mutableMapOf<String, ProviderHealthRecord>()
        val models = mutableMapOf<ModelHealthKey, ModelHealthRecord>()
        prefs(app).all.forEach { (key, raw) ->
            if (raw !is String || (!key.startsWith(PREFIX) && !key.startsWith("model."))) return@forEach
            runCatching {
                val json = JSONObject(raw)
                val checkedAt = json.getLong("checkedAt")
                if (checkedAt <= 0) return@runCatching
                if (key.startsWith(PREFIX)) {
                    // Older records could contain a raw upstream error and were not catalog evidence.
                    if (json.optString("modelId").isNotBlank()) return@runCatching
                    val state = ProviderHealthState.valueOf(json.getString("state"))
                    if (state == ProviderHealthState.HEALTHY) return@runCatching
                    catalog[key.removePrefix(PREFIX)] = ProviderHealthRecord(state, "", checkedAt, json.optString("message"))
                } else {
                    val modelKey = ModelHealthKey(json.getString("providerId"), json.getString("id"))
                    if (key != modelKey.storageKey()) return@runCatching
                    models[modelKey] = ModelHealthRecord(json.getString("wireModelId"), json.getBoolean("verified"),
                        checkedAt, json.optString("message"))
                }
            }
        }
        mutableRecords.value = catalog
        mutableModelRecords.value = models
    }

    private fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/** Never surface or persist raw URLs, credentials, request bodies, or upstream error text. */
internal fun connectionHealthFailure(failure: Throwable): String = when (failure) {
    is ProviderAuthException -> "凭据验证失败，请检查 API Key 或登录状态"
    is AgentModelFailure -> when (failure.code) {
        "HTTP_301", "HTTP_302", "HTTP_307", "HTTP_308" ->
            "服务端返回了重定向（HTTP ${failure.code.substringAfter('_')}），请改填最终地址或使用 HTTPS"
        "HTTP_401" -> "鉴权失败（HTTP 401）"
        "HTTP_403" -> "访问被拒绝（HTTP 403）"
        "HTTP_404" -> "接口或模型不存在（HTTP 404）"
        "HTTP_429" -> "服务限流或额度受限（HTTP 429）"
        "MODEL_TIMEOUT" -> "连接超时"
        else -> failure.code.takeIf { it.matches(Regex("HTTP_[1-5][0-9]{2}")) }
            ?.let { "接口请求失败（HTTP ${it.substringAfter('_')}）" } ?: "模型接口请求失败"
    }
    is IllegalArgumentException -> when {
        failure.message?.contains("必须使用 HTTPS") == true ->
            "非本机 HTTP 服务被拦截，请在服务商设置中开启「允许此服务商使用 HTTP」"
        failure.message?.contains("HTTP model endpoint must not contain") == true ->
            "HTTP 接口地址不能包含内嵌账号密码、查询参数或锚点"
        else -> "接口配置无效，请检查 Base URL 与协议设置"
    }
    is javax.net.ssl.SSLException -> "TLS/HTTPS 握手失败，请检查证书或确认接口是否应使用 HTTP"
    is java.io.IOException -> "无法连接，请检查网络和接口地址"
    is ProbeTimedOut -> "检测超时"
    else -> "没有获得预期响应，请检查接口或模型配置"
}

private class ProbeTimedOut : RuntimeException()

internal object ProviderConnectionProbe {
    /** Explicit model probe; only for text-capable models and never fans out to other models. */
    suspend fun test(context: Context, provider: ProviderSetting, model: Model): Result<ProviderProbeResult> {
        val account = withContext(Dispatchers.IO) { currentAccount(provider) }
        val result = testText(context, provider, model)
        recordIfCurrent(context, provider, model, account, result)
        return result
    }

    /** A candidate draft can be tested, but its result must not attach to the saved provider. */
    suspend fun testDraft(provider: ProviderSetting): Result<ProviderProbeResult> {
        val model = provider.models.firstOrNull { provider.chatSelectionIssue(it) == null }
            ?: return Result.failure(IllegalStateException("请先添加并启用文本对话模型"))
        return testText(null, provider, model)
    }

    suspend fun testCatalog(context: Context, provider: ProviderSetting): Result<RemoteModelCatalog> {
        val account = withContext(Dispatchers.IO) { currentAccount(provider) }
        val result = withTimeoutOrNull(30_000L) { RemoteModelFetcher.fetchCatalog(provider) }
            ?: Result.failure(ProbeTimedOut())
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        withContext(Dispatchers.IO) {
            ProviderRepository.mutationMutex.withLock {
                val current = ProviderRepository.providerById(provider.id)
                if (current == null || !RemoteModelCatalog(emptyList(), provider, null).matches(current) ||
                    !accountIsCurrent(provider, result.getOrNull()?.accountBinding ?: account)) return@withLock
                result.fold(
                    { catalog -> if (!catalog.publishedPresets) ProviderConnectionHealthStore.recordCatalogSuccess(context, provider.id) },
                    { ProviderConnectionHealthStore.recordCatalogFailure(context, provider.id, connectionHealthFailure(it)) },
                )
            }
        }
        return result
    }

    private fun currentAccount(provider: ProviderSetting): ProviderCredentialBinding? =
        if (ProviderAuthModes.isOAuth(provider.authMode)) {
            try { ProviderCredentialRepository.binding(provider.id, provider.authMode) }
            catch (_: ProviderAuthException) { null }
        } else null

    private fun accountIsCurrent(provider: ProviderSetting, account: ProviderCredentialBinding?): Boolean =
        if (account == null) currentAccount(provider) == null
        else try { ProviderCredentialRepository.isCurrent(account) } catch (_: ProviderAuthException) { false }

    private suspend fun recordIfCurrent(
        context: Context, provider: ProviderSetting, model: Model,
        account: ProviderCredentialBinding?, result: Result<ProviderProbeResult>,
    ) =
        withContext(Dispatchers.IO) {
            ProviderRepository.mutationMutex.withLock {
                val current = ProviderRepository.providerById(provider.id) ?: return@withLock
                if (!RemoteModelCatalog(emptyList(), provider, null).matches(current) || provider.customBody != current.customBody ||
                    current.models.none { it.copy(sortOrder = model.sortOrder) == model } ||
                    !accountIsCurrent(provider, account)) return@withLock
                val error = result.exceptionOrNull()
                // Never attach a successful call to an unidentified OAuth account.
                if (error !is AgentRunCancelledException && (error != null || account != null || !ProviderAuthModes.isOAuth(provider.authMode))) {
                    ProviderConnectionHealthStore.recordModel(context, provider.id, model, error == null,
                        error?.let(::connectionHealthFailure) ?: "文本调用验证成功")
                }
            }
        }

    private suspend fun testText(context: Context?, provider: ProviderSetting, model: Model): Result<ProviderProbeResult> {
        provider.chatSelectionIssue(model)?.let { return Result.failure(IllegalArgumentException(it)) }
        return withTimeoutOrNull(30_000L) {
            withContext(Dispatchers.IO) {
                suspendCancellableCoroutine { pending ->
                    val controller = AgentRunController()
                    pending.invokeOnCancellation { controller.cancel() }
                    val result = try {
                        val baseConfig = RuntimeConfigRepository.buildRuntimeConfig(provider, model)
                        val canDisableThinking = baseConfig.reasoningCapabilities?.canDisable == true
                        val config = baseConfig.copy(
                            supportsTools = false, terminalTools = false, browserTools = false,
                            deviceDirectTools = false, deviceSensitiveReadTools = false,
                            deviceSensitiveActionTools = false, subagentTools = false, hostedWebSearchEnabled = false,
                            supportsSearchSuggestions = false, autoCompactionEnabled = false,
                            extraBodyJson = "", customBody = emptyList(),
                            reasoningEffort = if (canDisableThinking) io.github.mangi.nexo.data.model.ReasoningEffort.OFF else baseConfig.reasoningEffort,
                            thinkingEnabled = if (canDisableThinking) false else baseConfig.thinkingEnabled,
                        )
                        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "Reply only: OK"))
                        val startedNs = System.nanoTime()
                        var usage: AgentTokenUsage? = null
                        val response = ProviderClientFactory.getClient(config).complete(
                            ProviderRequest(config, messages, JSONArray(), purpose = ProviderRequestPurpose.CHAT,
                                budgetOutputTokenCeiling = 512), controller,
                        ) { event ->
                            if (event is ProviderEvent.Usage) {
                                usage = usage?.mergeCumulative(event.usage) ?: event.usage
                            }
                        }
                        val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
                        val ok = response.stopReason != AssistantStopReason.CONTENT_FILTER &&
                            (response.assistantMessage.opt("content") as? String)?.isNotBlank() == true
                        AgentRunMetricsStore.recordUtilityModelUsage(
                            operation = "connection_probe",
                            providerId = provider.id,
                            modelId = model.id,
                            modelName = model.displayName.ifBlank { model.modelId },
                            usage = usage,
                            durationMs = elapsedMs,
                            succeeded = ok,
                            context = context,
                        )
                        check(ok) { "未收到文本响应" }
                        Result.success(ProviderProbeResult(model.id, "文本调用验证成功"))
                    } catch (cancelled: CancellationException) {
                        pending.cancel(cancelled)
                        return@suspendCancellableCoroutine
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    } finally {
                        controller.cancel()
                    }
                    pending.resume(result)
                }
            }
        } ?: Result.failure(ProbeTimedOut())
    }
}
