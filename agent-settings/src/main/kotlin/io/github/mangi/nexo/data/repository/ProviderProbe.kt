package io.github.mangi.nexo.data.repository

import android.content.Context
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
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class ProviderProbeResult(val modelId: String, val message: String)

data class ModelProbeTarget(val provider: ProviderSetting, val model: Model)

fun providerSingleProbeTargets(provider: ProviderSetting): List<Model> =
    provider.models.asSequence()
        .filter(Model::isEnabled)
        .filterNot { it.source == ModelSource.LOCAL }
        .filter(Model::isChatModel)
        .sortedBy(Model::sortOrder)
        .toList()

fun providerModelProbeTargets(providers: List<ProviderSetting>): List<ModelProbeTarget> =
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

/** Never surface or persist raw URLs, credentials, request bodies, or upstream error text. */
fun connectionHealthFailure(failure: Throwable): String = when (failure) {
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

class ProviderProbe<C : ModelCallControl>(
    private val providers: ProviderStore<*>,
    private val health: ProviderConnectionHealthStore,
    private val fetchCatalog: suspend (ProviderSetting) -> Result<RemoteModelCatalog>,
    private val binding: (String, String) -> ProviderCredentialBinding,
    private val isCurrent: (ProviderCredentialBinding) -> Boolean,
    private val routing: RuntimeModelRouting,
    private val newController: () -> C,
    private val client: (ModelConfig) -> ModelProvider<C>,
    private val recordUsage: (Context?, ProviderSetting, Model, AgentTokenUsage?, Long, Boolean) -> Unit,
) {
    data class BatchResult(val succeeded: Int, val failed: Int, val skipped: Int)

    /** Cross-provider checks must skip changed models and private endpoints. */
    suspend fun testRemoteModels(context: Context, onProgress: (Int, Int) -> Unit): BatchResult? {
        val targets = withContext(Dispatchers.IO) { providerModelProbeTargets(providers.allProviders()) }
        if (targets.isEmpty()) return null
        var succeeded = 0
        var failed = 0
        var skipped = 0
        targets.forEachIndexed { index, target ->
            onProgress(index + 1, targets.size)
            val currentProvider = withContext(Dispatchers.IO) {
                providers.providerById(target.provider.id)
            }
            val currentModel = currentProvider?.models?.firstOrNull { it.id == target.model.id }
            if (currentProvider == null || currentModel == null || currentModel != target.model ||
                !currentProvider.isEnabled || !currentModel.isEnabled ||
                !currentModel.isChatModel() || currentModel.source == ModelSource.LOCAL ||
                ProviderEndpoint.isLocalOrPrivate(currentProvider.baseUrl)
            ) {
                skipped += 1
            } else {
                val result = test(context, currentProvider, currentModel)
                if (result.isSuccess) succeeded += 1 else failed += 1
            }
        }
        return BatchResult(succeeded, failed, skipped)
    }

    /** In one provider's detail view the user tests the latest version of each selected model. */
    suspend fun testProviderModels(
        context: Context, providerId: String, targets: List<Model>, onProgress: (Int, String) -> Unit,
    ) {
        targets.forEachIndexed { index, target ->
            onProgress(index + 1, target.id)
            val latestProvider = withContext(Dispatchers.IO) {
                providers.providerById(providerId)
            } ?: return@forEachIndexed
            val latestModel = latestProvider.models.firstOrNull { it.id == target.id }
                ?: return@forEachIndexed
            if (latestProvider.isEnabled && latestModel.isEnabled && latestModel.isChatModel()) {
                test(context, latestProvider, latestModel)
            }
        }
    }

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
        val result = withTimeoutOrNull(30_000L) { fetchCatalog(provider) }
            ?: Result.failure(ProbeTimedOut())
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        withContext(Dispatchers.IO) {
            providers.mutationMutex.withLock {
                val current = providers.providerById(provider.id)
                if (current == null || !RemoteModelCatalog(emptyList(), provider, null).matches(current) ||
                    !accountIsCurrent(provider, result.getOrNull()?.accountBinding ?: account)) return@withLock
                result.fold(
                    { catalog -> if (!catalog.publishedPresets) health.recordCatalogSuccess(context, provider.id) },
                    { health.recordCatalogFailure(context, provider.id, connectionHealthFailure(it)) },
                )
            }
        }
        return result
    }

    private fun currentAccount(provider: ProviderSetting): ProviderCredentialBinding? =
        if (ProviderAuthModes.isOAuth(provider.authMode)) {
            try { binding(provider.id, provider.authMode) }
            catch (_: ProviderAuthException) { null }
        } else null

    private fun accountIsCurrent(provider: ProviderSetting, account: ProviderCredentialBinding?): Boolean =
        if (account == null) currentAccount(provider) == null
        else try { isCurrent(account) } catch (_: ProviderAuthException) { false }

    private suspend fun recordIfCurrent(
        context: Context, provider: ProviderSetting, model: Model,
        account: ProviderCredentialBinding?, result: Result<ProviderProbeResult>,
    ) =
        withContext(Dispatchers.IO) {
            providers.mutationMutex.withLock {
                val current = providers.providerById(provider.id) ?: return@withLock
                if (!RemoteModelCatalog(emptyList(), provider, null).matches(current) || provider.customBody != current.customBody ||
                    current.models.none { it.copy(sortOrder = model.sortOrder) == model } ||
                    !accountIsCurrent(provider, account)) return@withLock
                val error = result.exceptionOrNull()
                // Never attach a successful call to an unidentified OAuth account.
                if (error !is AgentRunCancelledException && (error != null || account != null || !ProviderAuthModes.isOAuth(provider.authMode))) {
                    health.recordModel(context, provider.id, model, error == null,
                        error?.let(::connectionHealthFailure) ?: "文本调用验证成功")
                }
            }
        }

    private suspend fun testText(context: Context?, provider: ProviderSetting, model: Model): Result<ProviderProbeResult> {
        provider.chatSelectionIssue(model)?.let { return Result.failure(IllegalArgumentException(it)) }
        return withTimeoutOrNull(30_000L) {
            withContext(Dispatchers.IO) {
                suspendCancellableCoroutine { pending ->
                    val controller = newController()
                    pending.invokeOnCancellation { controller.cancel() }
                    val result = try {
                        val baseConfig = routing.buildRuntimeConfig(provider, model)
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
                        val response = client(config).complete(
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
                        recordUsage(context, provider, model, usage, elapsedMs, ok)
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
