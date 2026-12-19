package io.github.mangi.nexo.data.repository

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ServiceConnectionsStore(
    private val speechSettings: SpeechConfigurationStore,
    private val webTools: WebToolsStore,
    private val cloudTools: CloudToolsStore,
) {
    private val mutex = Mutex()
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()
    fun changed() { revision.update { it + 1 } }

    suspend fun values(context: Context, connection: ServiceConnection): List<String> = with(connection) {
        when (category) {
            "语音" -> speechSettings.credentials(context).let { stored -> speech.map(stored::value) }
            "网页" -> webTools.credentials(context).let { when (connection) {
                ServiceConnection.WEB_DEEPSEEK -> listOf(it.deepSeekApiKey)
                ServiceConnection.WEB_SEARCH -> listOf(it.customSearchApiKey)
                else -> listOf(it.customFetchApiKey)
            } }
            else -> cloudTools.credentials(context).let { when (connection) {
                ServiceConnection.CLOUD_DEEPSEEK -> listOf(it.deepSeekApiKey)
                ServiceConnection.CLOUD_BAILIAN -> listOf(it.bailianApiKey)
                ServiceConnection.CLOUD_BAIDU -> listOf(it.baiduApiKey, it.baiduSecretKey)
                else -> listOf(it.tencentSecretId, it.tencentSecretKey)
            } }
        }
    }

    suspend fun save(context: Context, connection: ServiceConnection, draft: List<String>, expected: List<String>) = mutex.withLock {
        val values = draft.map(String::trim)
        require(values.size == connection.labels.size && values.all { it.length <= 8192 && it.none(Char::isISOControl) })
        require(values.all(String::isBlank) || values.none(String::isBlank))
        check(values(context, connection) == expected)
        when (connection.category) {
            "语音" -> speechSettings.updateCredentials(context, connection.speech.zip(values).toMap())
            "网页" -> {
                val old = webTools.credentials(context)
                val updated = when (connection) {
                    ServiceConnection.WEB_DEEPSEEK -> old.copy(deepSeekApiKey = values[0])
                    ServiceConnection.WEB_SEARCH -> old.copy(customSearchApiKey = values[0])
                    else -> old.copy(customFetchApiKey = values[0])
                }
                webTools.saveCredentials(context, updated)
            }
            else -> {
                val old = cloudTools.credentials(context)
                val updated = when (connection) {
                    ServiceConnection.CLOUD_DEEPSEEK -> old.copy(deepSeekApiKey = values[0])
                    ServiceConnection.CLOUD_BAILIAN -> old.copy(bailianApiKey = values[0])
                    ServiceConnection.CLOUD_BAIDU -> old.copy(baiduApiKey = values[0], baiduSecretKey = values[1])
                    else -> old.copy(tencentSecretId = values[0], tencentSecretKey = values[1])
                }
                cloudTools.saveCredentials(context, updated)
            }
        }
        changed()
    }
}
