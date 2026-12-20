package io.github.mangi.nexo.agent.gateway

import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.cloud.CloudApiTransport
import io.github.mangi.nexo.agent.cloud.CloudMediaDownload
import io.github.mangi.nexo.agent.cloud.CloudMediaTools
import io.github.mangi.nexo.agent.cloud.CloudToolContext
import io.github.mangi.nexo.agent.model.ModelCallControl
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.model.completeSuspend
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRunMetricsStore
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import java.net.BindException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class NexoGatewayForegroundService : Service() {
    private val scope by lazy {
        io.github.mangi.nexo.NexoApp.scopeFor(application).service("NexoGatewayForegroundService")
    }
    private var launched = false
    private var serverStartId = 0
    private val closing = AtomicBoolean(false)
    private val server by lazy {
        NexoGatewayHttpServer(
            parentJob = scope.coroutineContext[kotlinx.coroutines.Job],
            authorized = NexoGatewayHost::authorized,
            onFailure = { scope.launch { stopGateway(serverStartId, "本地模型网关连接已中断") } },
            modelCatalog = { NexoGatewayModelCatalog.chatRoutes(ProviderRepository.allProviders()) },
            mediaCatalog = { NexoGatewayModelCatalog.mediaRoutes(ProviderRepository.allProviders()) },
            requestBuilder = NexoGatewayRequest(::resolveModelConfig),
            completeProvider = { request, controller, onEvent ->
                val runController = toRunController(controller)
                ProviderClientFactory.getClient(request.config).completeSuspend(request, runController, onEvent)
            },
            generateImage = { imageArgs, _, controller ->
                val runController = toRunController(controller)
                val captured = mutableListOf<Pair<String, ByteArray>>()
                val config = CloudToolsSettingsRepository.resolveRuntimeConfig(applicationContext)
                val result = CloudMediaTools.executeConfigured(
                        CloudToolContext(
                            androidContext = applicationContext,
                            controller = runController,
                            resolveInput = { throw IllegalArgumentException("Image references are not accepted by this endpoint") },
                            saveOutput = { name, mime, bytes ->
                                captured += mime to bytes.copyOf()
                                JSONObject().put("ok", true).put("label", name).put("mime_type", mime)
                            },
                            scopeKey = "gateway-image",
                        ),
                        imageArgs,
                        config,
                        transport = CloudApiTransport(),
                        downloader = CloudMediaDownload(),
                    )
                GatewayImageResult(
                    ok = result.optBoolean("ok", false),
                    images = captured,
                    error = result.optString("error").takeIf { it.isNotBlank() },
                )
            },
            createCallControl = { AgentRunController() },
            recordRequest = { route, protocol, usage, durationMs, succeeded ->
                AgentRunMetricsStore.recordUtilityModelUsage(
                    prices = ::AgentTokenPriceStore,
                    operation = "gateway_${protocol.name.lowercase()}",
                    providerId = route.providerId,
                    modelId = route.modelId,
                    modelName = route.name,
                    usage = usage,
                    durationMs = durationMs,
                    succeeded = succeeded,
                    context = applicationContext,
                    recordUnknownUsage = true,
                )
            },
            onMetricsError = { failure ->
                AndroidAgentLogger.warn(
                    "Gateway request metrics could not be saved (${failure.javaClass.simpleName})",
                )
            },
        )
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        serverStartId = startId
        if (intent?.action == STOP) {
            if (!intent.getBooleanExtra("queued_stop", false) || !NexoGatewayHost.desiredEnabled) stopGateway(startId)
            return START_NOT_STICKY
        }
        if (intent?.action != START || launched) return START_NOT_STICKY
        launched = true
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Nexo 模型网关", NotificationManager.IMPORTANCE_LOW),
            )
            startForeground(NOTIFICATION_ID, notification("正在建立本机连接"))
        } catch (_: Exception) {
            stopGateway(serverStartId, "无法启动前台服务，请检查通知权限")
            return START_NOT_STICKY
        }
        scope.launch(Dispatchers.IO) {
            try {
                NexoGatewayHost.activate(applicationContext)
                coroutineContext.ensureActive()
                val allowLan = NexoGatewayHost.lanEnabled(applicationContext)
                val port = server.start(port = NexoGatewayHost.PORT, allowLan = allowLan)
                coroutineContext.ensureActive()
                val address = NexoGatewayNetwork.loopbackUrl(port)
                val lanAddresses = if (allowLan) NexoGatewayNetwork.lanUrls(port) else emptyList()
                val status = if (lanAddresses.isEmpty()) address else "本机及局域网接入已开启"
                withContext(Dispatchers.Main.immediate) {
                    NexoGatewayHost.listening(address, lanAddresses)
                    startForeground(NOTIFICATION_ID, notification(status))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: BindException) {
                withContext(Dispatchers.Main.immediate) { stopGateway(serverStartId, "端口 ${NexoGatewayHost.PORT} 已被占用") }
            } catch (_: Exception) {
                withContext(Dispatchers.Main.immediate) { stopGateway(serverStartId, "本机模型网关启动失败") }
            }
        }
        return START_NOT_STICKY
    }

    private fun notification(detail: String): Notification {
        val stop = PendingIntent.getService(this, 0,
            Intent(this, NexoGatewayForegroundService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Nexo · 模型网关").setContentText(detail)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "停止网关", stop).build()).build()
    }

    private fun stopGateway(startId: Int, error: String? = null) {
        if (!stopSelfResult(startId)) return
        NexoGatewayHost.stopped(error)
        closeServer()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun closeServer() {
        scope.cancel()
        if (launched && closing.compareAndSet(false, true)) {
            Thread({
                try {
                    server.close()
                } catch (failure: Exception) {
                    AndroidAgentLogger.warn("Gateway shutdown failed (${failure.javaClass.simpleName})")
                }
            }, "nexo-gateway-shutdown").start()
        }
    }

    override fun onDestroy() {
        closeServer()
        NexoGatewayHost.stopped(NexoGatewayHost.state.value.error)
        super.onDestroy()
    }

    private suspend fun resolveModelConfig(route: GatewayModelRoute): ModelConfig {
        val provider = ProviderRepository.allProviders().firstOrNull { it.id == route.providerId }
            ?: throw GatewayRequestException(404, "model_not_found", "Model provider is no longer available")
        val model = provider.models.firstOrNull { it.modelId == route.modelId && it.isEnabled }
            ?: throw GatewayRequestException(404, "model_not_found", "Model is no longer enabled")
        return RuntimeConfigRepository.buildRuntimeConfig(provider, model)
    }

    private fun toRunController(control: ModelCallControl): AgentRunController =
        control as? AgentRunController ?: AgentRunController().also { run ->
            control.registerCancel(run::cancel)
        }

    companion object {
        const val START = "io.github.zhh_lgtm.nexo.MODEL_GATEWAY_START"
        const val STOP = "io.github.zhh_lgtm.nexo.MODEL_GATEWAY_STOP"
        private const val CHANNEL = "nexo_model_gateway"
        private const val NOTIFICATION_ID = 3425
    }
}
