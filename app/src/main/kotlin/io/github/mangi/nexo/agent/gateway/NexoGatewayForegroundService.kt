package io.github.mangi.nexo.agent.gateway

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import io.github.mangi.nexo.R
import java.net.BindException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class NexoGatewayForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var launched = false
    private val server by lazy {
        NexoGatewayHttpServer(
            NexoGatewayHost::authorized,
            androidContext = applicationContext,
            onFailure = { scope.launch { stopGateway("本地模型网关连接已中断") } },
            recordRequest = { route, protocol, usage, durationMs, succeeded ->
                io.github.mangi.nexo.agent.runtime.AgentRunMetricsStore.recordUtilityModelUsage(
                    operation = "gateway_${protocol.name.lowercase()}",
                    providerId = route.provider.id,
                    modelId = route.model.modelId,
                    modelName = route.name,
                    usage = usage,
                    durationMs = durationMs,
                    succeeded = succeeded,
                    context = applicationContext,
                    recordUnknownUsage = true,
                )
            },
        )
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { stopGateway(); return START_NOT_STICKY }
        if (intent?.action != START || launched) return START_NOT_STICKY
        launched = true
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Nexo 模型网关", NotificationManager.IMPORTANCE_LOW),
            )
            startForeground(NOTIFICATION_ID, notification("正在建立本机连接"))
        } catch (_: Exception) {
            stopGateway("无法启动前台服务，请检查通知权限")
            return START_NOT_STICKY
        }
        scope.launch(Dispatchers.IO) {
            try {
                NexoGatewayHost.activate(applicationContext)
                val allowLan = NexoGatewayHost.lanEnabled(applicationContext)
                val port = server.start(allowLan = allowLan)
                val address = NexoGatewayNetwork.loopbackUrl(port)
                val lanAddresses = if (allowLan) NexoGatewayNetwork.lanUrls(port) else emptyList()
                NexoGatewayHost.listening(address, lanAddresses)
                val status = if (lanAddresses.isEmpty()) address else "本机及局域网接入已开启"
                launch(Dispatchers.Main.immediate) { startForeground(NOTIFICATION_ID, notification(status)) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: BindException) {
                withContext(Dispatchers.Main.immediate) { stopGateway("端口 ${NexoGatewayHost.PORT} 已被占用") }
            } catch (_: Exception) {
                withContext(Dispatchers.Main.immediate) { stopGateway("本机模型网关启动失败") }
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

    private fun stopGateway(error: String? = null) {
        NexoGatewayHost.stopped(error)
        if (launched) runCatching { server.close() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        if (launched) runCatching { server.close() }
        NexoGatewayHost.stopped(NexoGatewayHost.state.value.error)
        super.onDestroy()
    }

    companion object {
        const val START = "io.github.zhh_lgtm.nexo.MODEL_GATEWAY_START"
        const val STOP = "io.github.zhh_lgtm.nexo.MODEL_GATEWAY_STOP"
        private const val CHANNEL = "nexo_model_gateway"
        private const val NOTIFICATION_ID = 3425
    }
}
