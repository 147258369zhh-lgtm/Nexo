package io.github.mangi.nexo.agent.capability

import android.content.Context
import io.github.mangi.nexo.agent.connector.CloudDriveProvider
import io.github.mangi.nexo.agent.connector.ConnectorConfigStore
import io.github.mangi.nexo.agent.connector.ConnectorCredentialAliases
import io.github.mangi.nexo.agent.connector.MailDirectory
import io.github.mangi.nexo.agent.connector.SavedConnectorConfig
import io.github.mangi.nexo.agent.mcp.McpOAuthCredentialStore
import io.github.mangi.nexo.data.repository.McpSecretStore
import io.github.mangi.nexo.fork.a2a.A2ASecretStore
import io.github.zhh_lgtm.nexo.kernel.api.CapabilitySecretCustodian
import java.security.MessageDigest

/**
 * Single secret-custody facade over [McpSecretStore], [McpOAuthCredentialStore], and [A2ASecretStore]
 * ([ConnectorCredentialAliases], [ConnectorConfigStore]).
 *
 * Preserves all existing Android Keystore aliases without migration, provides uniform ciphertext-derived
 * [secretRevision] digests for sensitive egress approval, and performs atomic namespace revocation.
 */
class UnifiedSecretCustodian(
    context: Context,
    private val mcpSecrets: McpSecretStore,
    private val mcpOAuthSecrets: McpOAuthCredentialStore = McpOAuthCredentialStore(context.applicationContext),
    private val a2aSecrets: A2ASecretStore = A2ASecretStore(context.applicationContext),
    private val connectorConfigs: ConnectorConfigStore = ConnectorConfigStore(context.applicationContext, a2aSecrets),
) : CapabilitySecretCustodian {

    private sealed interface Target {
        data class Mcp(val serverId: String) : Target
        data class OAuth(val serverId: String) : Target
        data class OpenApi(val connectorId: String) : Target
        data class Connector(val connectorId: String) : Target
        data class Mail(val presetId: String) : Target
        data class Cloud(val provider: CloudDriveProvider) : Target
        data class Raw(val alias: String) : Target
    }

    override fun hasSecret(alias: String): Boolean = when (val target = parseTarget(alias)) {
        is Target.Mcp -> {
            val id = target.serverId
            mcpSecrets.encryptedSnapshot(id) != null ||
                mcpSecrets.protectedEncryptedSnapshot(id) != null ||
                mcpSecrets.oauthBindingSnapshot(id) != null ||
                runCatching { mcpOAuthSecrets.revision(id) }.getOrNull() != null
        }

        is Target.OAuth -> {
            val id = target.serverId
            runCatching { mcpOAuthSecrets.revision(id) }.getOrNull() != null ||
                mcpSecrets.oauthBindingSnapshot(id) != null
        }

        is Target.OpenApi -> {
            mcpSecrets.encryptedSnapshot(apiConnectorSecretKey(target.connectorId)) != null
        }

        is Target.Connector -> {
            val current = connectorSecretAlias(target.connectorId)
            a2aSecrets.encryptedSnapshot(current) != null ||
                hasSavedLegacyConnectorSecret(target.connectorId)
        }

        is Target.Mail -> {
            val (current, retired) = mailAliases(target.presetId)
            a2aSecrets.encryptedSnapshot(current) != null ||
                a2aSecrets.encryptedSnapshot(retired) != null
        }

        is Target.Cloud -> {
            val (current, retired) = cloudAliases(target.provider)
            a2aSecrets.encryptedSnapshot(current) != null ||
                a2aSecrets.encryptedSnapshot(retired) != null
        }

        is Target.Raw -> {
            A2ASecretStore.requireValidAlias(target.alias)
            a2aSecrets.encryptedSnapshot(target.alias) != null
        }
    }

    override fun secretRevision(alias: String): String = when (val target = parseTarget(alias)) {
        is Target.Mcp -> {
            val id = target.serverId
            val parts = listOfNotNull(
                mcpSecrets.encryptedSnapshot(id)?.let { "bearer:$it" },
                mcpSecrets.protectedEncryptedSnapshot(id)?.let { "protected:$it" },
                mcpSecrets.oauthBindingSnapshot(id)?.let { "oauth_binding:$it" },
                runCatching { mcpOAuthSecrets.revision(id) }.getOrNull()?.let { "oauth_slot:$it" },
                mcpSecrets.credentialGeneration(id)?.let { "gen:$it" },
            )
            if (parts.isEmpty()) "" else sha256Revision("mcp:$id", parts.joinToString("\u0000"))
        }

        is Target.OAuth -> {
            val id = target.serverId
            val parts = listOfNotNull(
                mcpSecrets.oauthBindingSnapshot(id)?.let { "oauth_binding:$it" },
                runCatching { mcpOAuthSecrets.revision(id) }.getOrNull()?.let { "oauth_slot:$it" },
            )
            if (parts.isEmpty()) "" else sha256Revision("oauth:$id", parts.joinToString("\u0000"))
        }

        is Target.OpenApi -> {
            val snapshot = mcpSecrets.encryptedSnapshot(apiConnectorSecretKey(target.connectorId))
            if (snapshot == null) "" else sha256Revision("openapi:${target.connectorId}", snapshot)
        }

        is Target.Connector -> {
            val saved = findSavedConnector(target.connectorId)
            val current = connectorSecretAlias(target.connectorId)
            val snapshot = a2aSecrets.encryptedSnapshot(current)
                ?: saved?.let { a2aSecrets.encryptedSnapshot(legacyConnectorAlias(target.connectorId)) }
            if (snapshot == null) "" else {
                val rev = saved?.credentialRevision?.toString().orEmpty()
                sha256Revision("connector:${target.connectorId}", "$rev\u0000$snapshot")
            }
        }

        is Target.Mail -> {
            val (current, retired) = mailAliases(target.presetId)
            val active = a2aSecrets.encryptedSnapshot(current)?.let { "cur:$it" }
                ?: a2aSecrets.encryptedSnapshot(retired)?.let { "ret:$it" }
            if (active == null) "" else sha256Revision("mail:${target.presetId}", active)
        }

        is Target.Cloud -> {
            val (current, retired) = cloudAliases(target.provider)
            val active = a2aSecrets.encryptedSnapshot(current)?.let { "cur:$it" }
                ?: a2aSecrets.encryptedSnapshot(retired)?.let { "ret:$it" }
            if (active == null) "" else sha256Revision("cloud:${cloudCode(target.provider)}", active)
        }

        is Target.Raw -> {
            A2ASecretStore.requireValidAlias(target.alias)
            val snapshot = a2aSecrets.encryptedSnapshot(target.alias)
            if (snapshot == null) "" else sha256Revision("raw:${target.alias}", snapshot)
        }
    }

    override fun readSecret(alias: String): String? = when (val target = parseTarget(alias)) {
        is Target.Mcp -> mcpSecrets.bearerToken(target.serverId)
        is Target.OAuth -> mcpOAuthSecrets.loadOpaque(target.serverId)
        is Target.OpenApi -> mcpSecrets.bearerToken(apiConnectorSecretKey(target.connectorId))
        is Target.Connector -> {
            val saved = findSavedConnector(target.connectorId)
            if (saved != null) connectorConfigs.tokenOrThrow(saved)
            else a2aSecrets.load(connectorSecretAlias(target.connectorId))
        }

        is Target.Mail -> {
            val preset = MailDirectory.find(target.presetId)
            if (preset != null) ConnectorCredentialAliases.mail(preset).load(a2aSecrets)
            else {
                val (current, retired) = mailAliases(target.presetId)
                a2aSecrets.load(current) ?: a2aSecrets.load(retired)
            }
        }

        is Target.Cloud -> ConnectorCredentialAliases.drive(target.provider).load(a2aSecrets)
        is Target.Raw -> {
            A2ASecretStore.requireValidAlias(target.alias)
            a2aSecrets.load(target.alias)
        }
    }

    override fun writeSecret(alias: String, secret: String) {
        require(secret.isNotBlank()) { "Secret value must not be blank" }
        when (val target = parseTarget(alias)) {
            is Target.Mcp -> mcpSecrets.setBearerToken(target.serverId, secret)
            is Target.OAuth -> {
                mcpOAuthSecrets.saveOpaque(target.serverId, secret)
                runCatching { mcpSecrets.clear(legacyOAuthCustodianKey(target.serverId)) }
            }
            is Target.OpenApi -> mcpSecrets.setBearerToken(apiConnectorSecretKey(target.connectorId), secret)
            is Target.Connector -> {
                val saved = findSavedConnector(target.connectorId)
                if (saved != null) connectorConfigs.updateToken(target.connectorId, secret)
                else a2aSecrets.save(connectorSecretAlias(target.connectorId), secret)
            }

            is Target.Mail -> {
                val preset = MailDirectory.find(target.presetId)
                if (preset != null) ConnectorCredentialAliases.mail(preset).save(a2aSecrets, secret)
                else {
                    val (current, retired) = mailAliases(target.presetId)
                    a2aSecrets.saveReplacing(current, secret, retired)
                }
            }

            is Target.Cloud -> ConnectorCredentialAliases.drive(target.provider).save(a2aSecrets, secret)
            is Target.Raw -> {
                A2ASecretStore.requireValidAlias(target.alias)
                a2aSecrets.save(target.alias, secret)
            }
        }
    }

    override fun deleteSecret(alias: String): Boolean {
        val existed = hasSecret(alias)
        when (val target = parseTarget(alias)) {
            is Target.Mcp -> {
                val id = target.serverId
                mcpSecrets.clear(id)
                mcpSecrets.restoreProtectedEncryptedSnapshot(id, null)
                mcpSecrets.restoreOAuthBinding(id, null)
                mcpSecrets.setCredentialGeneration(id, null)
                runCatching { mcpOAuthSecrets.remove(id) }
            }

            is Target.OAuth -> {
                val id = target.serverId
                mcpSecrets.restoreOAuthBinding(id, null)
                runCatching { mcpSecrets.clear(legacyOAuthCustodianKey(id)) }
                runCatching { mcpOAuthSecrets.remove(id) }
            }

            is Target.OpenApi -> {
                mcpSecrets.clear(apiConnectorSecretKey(target.connectorId))
            }

            is Target.Connector -> {
                val saved = findSavedConnector(target.connectorId)
                val current = connectorSecretAlias(target.connectorId)
                if (saved != null) {
                    connectorConfigs.updateToken(target.connectorId, null)
                }
                a2aSecrets.delete(current)
            }

            is Target.Mail -> {
                val preset = MailDirectory.find(target.presetId)
                if (preset != null) ConnectorCredentialAliases.mail(preset).delete(a2aSecrets)
                else {
                    val (current, retired) = mailAliases(target.presetId)
                    a2aSecrets.deleteAliases(current, retired)
                }
            }

            is Target.Cloud -> ConnectorCredentialAliases.drive(target.provider).delete(a2aSecrets)
            is Target.Raw -> {
                A2ASecretStore.requireValidAlias(target.alias)
                a2aSecrets.delete(target.alias)
            }
        }
        return existed
    }

    fun connectorConfigStore(): ConnectorConfigStore = connectorConfigs

    internal fun a2aSecretStore(): A2ASecretStore = a2aSecrets

    internal fun mcpSecretStore(): McpSecretStore = mcpSecrets

    fun readConnectorToken(config: SavedConnectorConfig): String? =
        connectorConfigs.tokenOrThrow(config)

    private fun findSavedConnector(connectorId: String): SavedConnectorConfig? =
        runCatching { connectorConfigs.load().firstOrNull { it.id == connectorId } }.getOrNull()

    private fun hasSavedLegacyConnectorSecret(connectorId: String): Boolean {
        if (findSavedConnector(connectorId) == null) return false
        return a2aSecrets.encryptedSnapshot(legacyConnectorAlias(connectorId)) != null
    }

    private fun parseTarget(rawAlias: String): Target {
        val alias = rawAlias.trim()
        require(alias.isNotEmpty()) { "Secret alias must not be blank" }
        return when {
            alias.startsWith(PREFIX_MCP) -> Target.Mcp(requireNonBlankSegment(alias.removePrefix(PREFIX_MCP), alias))
            alias.startsWith(PREFIX_OAUTH) -> Target.OAuth(requireNonBlankSegment(alias.removePrefix(PREFIX_OAUTH), alias))
            alias.startsWith(PREFIX_OPENAPI) -> Target.OpenApi(requireNonBlankSegment(alias.removePrefix(PREFIX_OPENAPI), alias))
            alias.startsWith(PREFIX_CONNECTOR) -> Target.Connector(requireNonBlankSegment(alias.removePrefix(PREFIX_CONNECTOR), alias))
            alias.startsWith(PREFIX_MAIL) -> Target.Mail(requireValidMailPresetId(alias.removePrefix(PREFIX_MAIL)))
            alias.startsWith(PREFIX_CLOUD) -> Target.Cloud(parseCloudProvider(alias.removePrefix(PREFIX_CLOUD)))
            else -> Target.Raw(alias)
        }
    }

    private fun requireNonBlankSegment(segment: String, fullAlias: String): String {
        val trimmed = segment.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= 256 && trimmed.none(Char::isISOControl)) {
            "Invalid secret alias segment: $fullAlias"
        }
        return trimmed
    }

    private fun requireValidMailPresetId(raw: String): String {
        val id = raw.trim().lowercase()
        require(MAIL_PRESET_ID_PATTERN.matches(id)) { "Invalid mail secret alias: $raw" }
        return id
    }

    private fun parseCloudProvider(raw: String): CloudDriveProvider = when (raw.trim().lowercase()) {
        "115", "drive_115", "drive115" -> CloudDriveProvider.DRIVE_115
        "123", "drive_123", "drive123" -> CloudDriveProvider.DRIVE_123
        else -> throw IllegalArgumentException("Unsupported cloud drive secret alias: $raw")
    }

    private fun mailAliases(presetId: String): Pair<String, String> =
        "nexo-mail.$presetId" to "eta-mail.$presetId"

    private fun cloudAliases(provider: CloudDriveProvider): Pair<String, String> = when (provider) {
        CloudDriveProvider.DRIVE_115 -> "nexo-drive.115" to "eta-drive.115"
        CloudDriveProvider.DRIVE_123 -> "nexo-drive.123" to "eta-drive.123"
    }

    private fun cloudCode(provider: CloudDriveProvider): String = when (provider) {
        CloudDriveProvider.DRIVE_115 -> "115"
        CloudDriveProvider.DRIVE_123 -> "123"
    }

    private fun legacyOAuthCustodianKey(serverId: String): String = "oauth_custodian_$serverId"

    private fun connectorSecretAlias(id: String): String =
        "c2-" + sha256Hex(id).take(60)

    private fun legacyConnectorAlias(id: String): String =
        "connector_${id.lowercase().replace(Regex("[^a-z0-9._-]"), "_")}".take(64)

    private fun sha256Revision(namespaceKey: String, material: String): String =
        "sha256:" + sha256Hex("$namespaceKey\u0000$material")

    private fun sha256Hex(input: String): String = MessageDigest.getInstance("SHA-256")
        .digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        const val PREFIX_MCP = CapabilitySecretAliases.PREFIX_MCP
        const val PREFIX_OAUTH = CapabilitySecretAliases.PREFIX_OAUTH
        const val PREFIX_OPENAPI = CapabilitySecretAliases.PREFIX_OPENAPI
        const val PREFIX_CONNECTOR = CapabilitySecretAliases.PREFIX_CONNECTOR
        const val PREFIX_MAIL = "mail:"
        const val PREFIX_CLOUD = "cloud:"

        private val MAIL_PRESET_ID_PATTERN = Regex("[a-z0-9][a-z0-9._-]{0,47}")

        fun mcpAlias(serverId: String): String = CapabilitySecretAliases.mcpAlias(serverId)
        fun oauthAlias(serverId: String): String = CapabilitySecretAliases.oauthAlias(serverId)
        fun openApiAlias(connectorId: String): String = CapabilitySecretAliases.openApiAlias(connectorId)
        fun connectorAlias(connectorId: String): String = CapabilitySecretAliases.connectorAlias(connectorId)
        fun mailAlias(presetId: String): String = "$PREFIX_MAIL$presetId"
        fun cloudAlias(provider: CloudDriveProvider): String =
            "$PREFIX_CLOUD${if (provider == CloudDriveProvider.DRIVE_115) "115" else "123"}"
    }
}
