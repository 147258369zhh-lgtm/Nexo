package io.github.mangi.nexo.agent.mcp.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

abstract class LocalMcpService : Service() {
    protected abstract val host: LocalMcpHost
    protected abstract val notificationIcon: Int
    protected abstract val versionName: String
    protected open fun virtualDisplayAvailable(): Boolean = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var launched = false
    private var serverStartId = 0
    private val http by lazy {
        val audit = { tool: String, result: String -> host.audit(applicationContext, tool, result) }
        val dispatcher = McpServerDispatcher(
            settings = { host.settings.value },
            deviceStatus = {
                val battery = getSystemService(BatteryManager::class.java)
                JSONObject().put("android", Build.VERSION.RELEASE).put("charging", battery.isCharging)
                    .put("batteryPercent", battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
                    .put("virtualDisplayAvailable", virtualDisplayAvailable())
            },
            audit = audit,
            serverVersion = versionName,
        )
        McpHttpServer(dispatcher, host::authorized, audit) { scope.launch { stop(serverStartId, "本地 MCP 连接已中断") } }
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        serverStartId = startId
        if (intent?.action != START) {
            if (intent?.getBooleanExtra("queued_stop", false) != true || !host.desiredEnabled) stop(startId)
            return START_NOT_STICKY
        }
        if (launched) return START_NOT_STICKY
        launched = true
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "本地 MCP", NotificationManager.IMPORTANCE_LOW),
            )
            startForeground(ID, notification("正在建立本地连接"))
        } catch (_: Exception) {
            stop(serverStartId, "无法启动前台服务，请检查通知权限")
            return START_NOT_STICKY
        }
        scope.launch {
            try {
                val app = applicationContext
                val address = withContext(Dispatchers.IO) {
                    host.load(app)
                    host.token(app)
                    val alias = host.settings.value.tlsAlias
                    val bind = if (alias == null) InetAddress.getByName("127.0.0.1") else McpServerAccess.wifiAddress(app)
                    val tls = alias?.let { McpServerAccess.tls(app, it, bind) }
                    http.start(bind, LocalMcpHost.PORT, tls)
                    "${if (tls != null) "https" else "http"}://${bind.hostAddress}:${LocalMcpHost.PORT}/mcp"
                }
                host.listening(address)
                startForeground(ID, notification(address))
                while (isActive) {
                    delay(30_000)
                    withContext(Dispatchers.IO) {
                        host.refreshHistory(app)
                        if (host.settings.value.tlsAlias != null) {
                            check(address == "https://${McpServerAccess.wifiAddress(app).hostAddress}:${LocalMcpHost.PORT}/mcp")
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: java.net.BindException) {
                stop(serverStartId, "端口 8791 被占用，请释放端口后重试")
            } catch (_: Exception) {
                stop(serverStartId, if (host.settings.value.tlsAlias != null) "请检查 Wi-Fi 和匹配当前地址的服务器证书" else "服务启动失败，请尝试重置令牌")
            }
        }
        return START_NOT_STICKY
    }

    private fun notification(detail: String): Notification {
        val stop = PendingIntent.getService(this, 0,
            Intent(this, javaClass).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL).setSmallIcon(notificationIcon)
            .setContentTitle("Nexo · 本地 MCP").setContentText(detail)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "停止服务", stop).build()).build()
    }

    private fun stop(startId: Int, error: String? = null) {
        if (!stopSelfResult(startId)) return
        scope.cancel()
        host.stopped(error)
        http.close()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }
    override fun onDestroy() {
        scope.cancel()
        http.close()
        host.stopped(host.state.value.error)
        super.onDestroy()
    }
    companion object {
        internal const val START = "io.github.zhh_lgtm.nexo.LOCAL_MCP_START"
        internal const val STOP = "io.github.zhh_lgtm.nexo.LOCAL_MCP_STOP"
        private const val CHANNEL = "nexo_local_mcp"
        private const val ID = 8791
    }
}
