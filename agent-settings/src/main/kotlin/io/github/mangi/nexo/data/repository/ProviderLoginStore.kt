package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.ModelCallControl
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.data.model.ProviderAccountSummary
import io.github.mangi.nexo.data.model.ProviderAuthException
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderLoginPrompt
import io.github.mangi.nexo.data.model.ProviderSetting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SoftwareConnectionResult(val account: ProviderAccountSummary, val modelCount: Int, val verifiedModelId: String)
data class SoftwareTestCandidate(val id: String, val name: String)

enum class ProviderLoginPhase { Idle, Loading, Saving, Authorizing, SyncingModels, AwaitingProbe, Probing, Disconnecting }

data class ProviderLoginState(
    val authMode: String = ProviderAuthModes.API_KEY,
    val account: ProviderAccountSummary? = null,
    val prompt: ProviderLoginPrompt? = null,
    val phase: ProviderLoginPhase = ProviderLoginPhase.Idle,
    val message: String? = null,
    val probeCandidates: List<SoftwareTestCandidate> = emptyList(),
) {
    val isBusy: Boolean get() = phase != ProviderLoginPhase.Idle
}

/** 登录会话归属当前配置页；浏览器切换不取消，离开页面则关闭轮询或回调监听。 */
class ProviderLoginStore<C : ModelCallControl>(
    private val providerId: String,
    parentScope: CoroutineScope,
    private val operations: ProviderLoginOperations<C>,
    private val newController: () -> C,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val mutableState = MutableStateFlow(ProviderLoginState())
    val state = mutableState.asStateFlow()
    private var operation: Job? = null
    private var controller: C? = null
    private var generation = 0L
    private var probeSelection: CompletableDeferred<String>? = null

    fun load(authMode: String, interrupted: Boolean = false) {
        if (mutableState.value.isBusy) return
        if (!ProviderAuthModes.isOAuth(authMode)) {
            mutableState.value = ProviderLoginState(authMode = authMode)
            return
        }
        runOperation(authMode, ProviderLoginPhase.Loading) { _, _ ->
            val account = withContext(ioDispatcher) { operations.account(providerId, authMode) }
            mutableState.value = mutableState.value.copy(
                account = account,
                message = if (interrupted) "登录已中断，请重试" else null,
            )
        }
    }

    fun login(provider: ProviderSetting) {
        if (mutableState.value.isBusy || provider.id != providerId) return
        runOperation(provider.authMode, ProviderLoginPhase.Saving) { activeController, attempt ->
            withContext(ioDispatcher) { operations.save(provider) }
            activeController.throwIfCancelled()
            mutableState.value = mutableState.value.copy(phase = ProviderLoginPhase.Authorizing)
            val account = withContext(ioDispatcher) {
                operations.login(providerId, provider.authMode, activeController, promptReceiver(activeController, attempt))
            }
            mutableState.value = mutableState.value.copy(account = account, prompt = null, phase = ProviderLoginPhase.SyncingModels)
            val count = withContext(ioDispatcher) { operations.syncModels(providerId, provider.authMode) }
            mutableState.value = mutableState.value.copy(message = "已登录，已同步 $count 个远端模型")
        }
    }

    /** Software connections have no provider row until the authenticated catalog is usable. */
    fun connectNew(provider: ProviderSetting) {
        if (mutableState.value.isBusy || provider.id != providerId || !ProviderAuthModes.isOAuth(provider.authMode)) return
        runOperation(provider.authMode, ProviderLoginPhase.Authorizing) { activeController, attempt ->
            val result = withContext(ioDispatcher) {
                operations.connectNew(provider, activeController, promptReceiver(activeController, attempt)) { models ->
                    withContext(scope.coroutineContext.minusKey(Job)) {
                        activeController.throwIfCancelled()
                        val choice = CompletableDeferred<String>()
                        probeSelection = choice
                        mutableState.value = mutableState.value.copy(
                            phase = ProviderLoginPhase.AwaitingProbe, prompt = null, probeCandidates = models,
                        )
                        try {
                            choice.await().also {
                                mutableState.value = mutableState.value.copy(
                                    phase = ProviderLoginPhase.Probing, probeCandidates = emptyList(),
                                )
                            }
                        } finally {
                            probeSelection = null
                        }
                    }
                }
            }
            mutableState.value = mutableState.value.copy(
                account = result.account,
                prompt = null,
                message = "已接入：目录有 ${result.modelCount} 个模型，已启用实际试跑的模型",
            )
        }
    }

    fun verifyModel(modelId: String) {
        val current = state.value
        if (current.phase == ProviderLoginPhase.AwaitingProbe && current.probeCandidates.any { it.id == modelId }) {
            probeSelection?.complete(modelId)
        }
    }

    private fun promptReceiver(controller: C, attempt: Long): (ProviderLoginPrompt) -> Unit = { prompt ->
        scope.launch {
            if (generation == attempt && !controller.isCancelled && mutableState.value.phase == ProviderLoginPhase.Authorizing) {
                mutableState.value = mutableState.value.copy(prompt = prompt)
            }
        }
    }

    fun disconnect() {
        val authMode = mutableState.value.authMode
        if (mutableState.value.isBusy || !ProviderAuthModes.isOAuth(authMode)) return
        runOperation(authMode, ProviderLoginPhase.Disconnecting) { activeController, _ ->
            val revoked = withContext(ioDispatcher) { operations.disconnect(providerId, authMode, activeController) }
            mutableState.value = mutableState.value.copy(
                account = null,
                message = if (revoked == false) "已退出登录，远端撤销未确认" else "已退出登录",
            )
        }
    }

    fun cancel() {
        controller?.cancel()
        operation?.cancel()
        mutableState.value = mutableState.value.copy(prompt = null)
    }

    fun close() {
        generation++
        controller?.cancel()
        scope.cancel()
    }

    private fun runOperation(
        authMode: String,
        phase: ProviderLoginPhase,
        action: suspend (C, Long) -> Unit,
    ) {
        val attempt = ++generation
        val activeController = newController()
        controller = activeController
        mutableState.value = mutableState.value.copy(authMode = authMode, phase = phase, prompt = null, message = null, probeCandidates = emptyList())
        operation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                action(activeController, attempt)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: AgentRunCancelledException) {
                // 取消是用户结束当前授权，不显示失败提示。
            } catch (error: Exception) {
                if (generation == attempt && !activeController.isCancelled) {
                    mutableState.value = mutableState.value.copy(
                        message = when (mutableState.value.phase) {
                            ProviderLoginPhase.SyncingModels -> "已登录，模型同步失败，请在模型页重新拉取"
                            else -> (error as? ProviderAuthException)?.message ?: when (phase) {
                                ProviderLoginPhase.Loading -> "无法读取登录状态，请重试"
                                ProviderLoginPhase.Disconnecting -> "退出登录失败，请重试"
                                else -> "登录失败，请重试"
                            }
                        },
                    )
                }
            } finally {
                activeController.cancel()
                if (generation == attempt) {
                    controller = null
                    mutableState.value = mutableState.value.copy(phase = ProviderLoginPhase.Idle, prompt = null, probeCandidates = emptyList())
                }
            }
        }
    }
}

interface ProviderLoginOperations<C : ModelCallControl> {
    suspend fun connectNew(provider: ProviderSetting, controller: C,
        onPrompt: (ProviderLoginPrompt) -> Unit,
        chooseTestModel: suspend (List<SoftwareTestCandidate>) -> String,
    ): SoftwareConnectionResult =
        error("当前调用不支持新增软件账号")
    suspend fun save(provider: ProviderSetting)
    fun account(providerId: String, authMode: String): ProviderAccountSummary?
    fun login(
        providerId: String,
        authMode: String,
        controller: C,
        onPrompt: (ProviderLoginPrompt) -> Unit,
    ): ProviderAccountSummary
    suspend fun syncModels(providerId: String, authMode: String): Int
    fun disconnect(providerId: String, authMode: String, controller: C): Boolean?
}
