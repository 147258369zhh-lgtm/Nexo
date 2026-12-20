package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.agent.connector.CloudDriveProvider
import io.github.mangi.nexo.agent.connector.ConnectorCredentialAliases
import io.github.mangi.nexo.core.safeLogType
import kotlinx.coroutines.CancellationException
import io.github.mangi.nexo.agent.connector.MailPreset
import io.github.zhh_lgtm.nexo.kernel.api.AliasCredentialStore

class ConnectorCredentialTransfer(
    private val storage: AliasCredentialStore,
    private val mailPresets: () -> List<MailPreset>,
    private val presetIdPattern: Regex,
    private val providerCode: (CloudDriveProvider) -> String,
    private val parseProvider: (String) -> CloudDriveProvider?,
    private val warn: (String) -> Unit,
) {
    fun captureMail(preferenceKeys: () -> Set<String>): Map<String, String> {
        val out = linkedMapOf<String, String>()
        mailPresets().forEach { preset ->
            read("mail") { ConnectorCredentialAliases.mail(preset).load(storage) }
                ?.let { out[preset.id] = it }
        }
        preferenceKeys().sorted().forEach { key ->
            val presetId = when {
                key.startsWith("nexo-mail.") -> key.removePrefix("nexo-mail.")
                key.startsWith("eta-mail.") -> key.removePrefix("eta-mail.")
                else -> null
            } ?: return@forEach
            if (presetId in out || !presetIdPattern.matches(presetId)) return@forEach
            read("custom mail") { storage.load("nexo-mail.$presetId") ?: storage.load("eta-mail.$presetId") }
                ?.let { out[presetId] = it }
        }
        return out
    }

    fun captureDrives(): Map<String, String> {
        val out = linkedMapOf<String, String>()
        CloudDriveProvider.entries.forEach { provider ->
            val code = providerCode(provider)
            read("cloud drive") { ConnectorCredentialAliases.drive(provider).load(storage) }
                ?.let { out[code] = it }
        }
        return out
    }

    fun restoreMail(credentials: Map<String, String>) {
        credentials.forEach { (presetId, payload) ->
            if (payload.isBlank()) return@forEach
            val preset = mailPresets().find { it.id == presetId }
            if (preset != null) {
                ConnectorCredentialAliases.mail(preset).save(storage, payload)
            } else if (presetIdPattern.matches(presetId)) {
                storage.saveReplacing("nexo-mail.$presetId", payload, "eta-mail.$presetId")
            }
        }
    }

    fun restoreDrives(credentials: Map<String, String>) {
        credentials.forEach { (code, payload) ->
            if (payload.isBlank()) return@forEach
            val provider = parseProvider(code) ?: return@forEach
            ConnectorCredentialAliases.drive(provider).save(storage, payload)
        }
    }

    private inline fun read(section: String, load: () -> String?): String? = try {
        load()?.takeIf(String::isNotBlank)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        warn("Skipped unreadable $section credential: ${failure.safeLogType()}")
        null
    }
}
