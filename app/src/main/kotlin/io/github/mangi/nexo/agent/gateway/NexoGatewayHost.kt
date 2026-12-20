package io.github.mangi.nexo.agent.gateway

import android.content.Context
import android.content.Intent
import io.github.mangi.nexo.data.repository.ProviderApiKeyCipher
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class NexoGatewayState(
    val address: String? = null,
    val lanAddresses: List<String> = emptyList(),
    val starting: Boolean = false,
    val error: String? = null,
)

internal object NexoGatewayHost {
    const val PORT = DEFAULT_GATEWAY_PORT
    private val mutableState = MutableStateFlow(NexoGatewayState())
    val state = mutableState.asStateFlow()
    @Volatile private var activeToken = ""

    @Synchronized fun token(context: Context, rotate: Boolean = false): String {
        val app = context.applicationContext
        val cipher = ProviderApiKeyCipher(app)
        val access = NexoGatewayAccess(
            file = File(app.noBackupFilesDir, NexoGatewayAccess.TOKEN_FILENAME),
            encrypt = cipher::encrypt,
            decrypt = cipher::decrypt,
        )
        val value = access.token(rotate)
        if (rotate && mutableState.value.address != null) activeToken = value
        return value
    }

    fun authorized(supplied: String): Boolean = desiredEnabled && NexoGatewayAccess.authorized(activeToken, supplied)

    fun lanEnabled(context: Context): Boolean = context.applicationContext
        .getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
        .getBoolean(ALLOW_LAN, false)

    fun setLanEnabled(context: Context, enabled: Boolean): Boolean {
        val app = context.applicationContext
        if (mutableState.value.address != null || mutableState.value.starting) return false
        return app.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
            .edit().putBoolean(ALLOW_LAN, enabled).commit()
    }

    @Volatile internal var desiredEnabled = false
        private set
    @Synchronized fun setEnabled(context: Context, enabled: Boolean) {
        desiredEnabled = enabled
        val app = context.applicationContext
        val intent = Intent(app, NexoGatewayForegroundService::class.java)
        if (enabled) {
            if (mutableState.value.address != null || mutableState.value.starting) return
            mutableState.value = NexoGatewayState(starting = true)
            runCatching { checkNotNull(app.startForegroundService(intent.setAction(NexoGatewayForegroundService.START))) }
                .onFailure { stopped("系统未允许启动网关前台服务") }
        } else {
            // Keep the live server and its token until STOP is accepted. Deny access immediately.
            runCatching { checkNotNull(app.startService(intent.setAction(NexoGatewayForegroundService.STOP).putExtra("queued_stop", true))) }
                .onFailure { stopped(); app.stopService(intent) }
        }
    }

    internal fun activate(context: Context): String {
        activeToken = token(context)
        return activeToken
    }

    internal fun listening(address: String, lanAddresses: List<String>) {
        mutableState.value = NexoGatewayState(address = address, lanAddresses = lanAddresses)
    }

    @Synchronized internal fun stopped(error: String? = null) {
        activeToken = ""
        mutableState.value = NexoGatewayState(error = error)
    }

    private const val SETTINGS = "nexo_gateway_settings"
    private const val ALLOW_LAN = "allow_lan"
}
