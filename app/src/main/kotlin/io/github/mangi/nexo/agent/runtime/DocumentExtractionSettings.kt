package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.model.ModelConfig
import java.security.MessageDigest

/** The local settings screen must ask separately for cloud use. Neither flag travels through IPC. */
internal object DocumentExtractionSettings {
    private const val STORE = "nexo_document_extraction"

    private fun key(conversation: String, config: ModelConfig): String {
        val identity = listOf(conversation, config.providerId, config.baseUrl, config.model).joinToString { "${it.length}:$it" }
        return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    fun save(context: Context, conversation: String, config: ModelConfig, enabled: Boolean, allowCloud: Boolean) {
        require(conversation.isNotBlank())
        val id = key(conversation, config)
        check(context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit()
            .putBoolean(id, enabled).putBoolean("cloud_$id", enabled && allowCloud).commit())
    }

    fun apply(context: Context, config: ModelConfig, conversation: String?, trusted: Boolean): ModelConfig {
        val id = conversation?.takeIf { trusted && it.isNotBlank() }?.let { key(it, config) }
        val settings = id?.let { context.getSharedPreferences(STORE, Context.MODE_PRIVATE) }
        return config.copy(
            externalDocumentExtractionEnabled = id != null && settings?.getBoolean(id, false) == true,
            externalDocumentCloudAuthorized = id != null && settings?.getBoolean("cloud_$id", false) == true,
        )
    }
}
