package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupJsonStreams
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import java.io.File

/** Check logical data against the same ownership rules used when exporting the selected modules. */
class SwitchPhonePayloadVerifier(private val layout: SwitchPhoneLayout) {
    private val json = NexoBackupJsonStreams.json

    fun readVerified(
        filesDir: File,
        directory: File,
        manifest: SwitchPhoneBackupManifest,
        onVerified: (BackupModuleId, SwitchPhoneModulePayload) -> Unit = { _, _ -> },
    ) {
        manifest.resolvedModules().forEach { module ->
            val file = File(directory, layout.archive.modulePayloadEntry(module))
            if (!file.isFile) throw NexoBackupException("备份缺少模块数据：${module.title}")
            val payload = runCatching {
                json.decodeFromString<SwitchPhoneModulePayload>(file.readText(Charsets.UTF_8))
            }.getOrElse { throw NexoBackupException("备份模块数据损坏：${module.title}", it) }
            if (payload.moduleId != module.wireId) {
                throw NexoBackupException("备份模块标识不匹配：${module.title}")
            }
            verifyLibraryData(module, payload, manifest.schemaVersion)
            verifyOwnership(filesDir, manifest, module, payload)
            onVerified(module, payload)
        }
    }

    fun verifyLibraryData(module: BackupModuleId, payload: SwitchPhoneModulePayload, schemaVersion: Int) {
        val bookmarksExpected = schemaVersion >= 2 && module == BackupModuleId.APP_SETTINGS
        if (bookmarksExpected != (payload.browserBookmarks != null) ||
            payload.resourceRoots.any { layout.archive.normalizeArchiveEntry(it).substringBefore('/') == "browser" }
        ) {
            throw NexoBackupException("备份中的收藏清单不完整或归属错误")
        }
        payload.browserBookmarks?.validate()
        val knowledge = payload.tables.filter { it.table.startsWith("kb_", ignoreCase = true) }
        if (schemaVersion >= 2 && module == BackupModuleId.MEMORY_AND_PERSONA) {
            SwitchPhoneKnowledge.validate(knowledge)
        } else if (knowledge.isNotEmpty()) {
            throw NexoBackupException("知识库备份数据归属错误")
        }
    }

    fun verifyOwnership(
        filesDir: File,
        manifest: SwitchPhoneBackupManifest,
        module: BackupModuleId,
        payload: SwitchPhoneModulePayload,
    ) {
        layout.validateLogicalTables(
            module, manifest.includeNotepad, payload.tables, payload.prefs, payload.miniAppDatabases,
        )
        layout.validateResources(filesDir, manifest, module, payload.resourceRoots)
    }

    fun verifySecrets(bytes: ByteArray, modules: Set<BackupModuleId>) {
        val bundle = json.decodeFromString<PortableSecretsBundle>(bytes.toString(Charsets.UTF_8))
        val selected = modules.mapTo(hashSetOf()) { it.wireId }
        if (bundle.selectedModules.any { it !in selected } || bundle.restoredProviderApiKeyCiphertexts.isNotEmpty()) {
            throw NexoBackupException("备份凭据模块列表无效")
        }
        val model = bundle.providerApiKeys.isNotEmpty() || bundle.providerCredentials.isNotEmpty() ||
            bundle.speechCredentials != null || bundle.cloudToolsCredentials != null
        val skills = bundle.mcpBearerTokens.isNotEmpty() || bundle.mcpProtectedCredentials.isNotEmpty() ||
            bundle.mcpOAuthCredentials.isNotEmpty() || bundle.mcpOAuthCustodianSecrets.isNotEmpty() ||
            bundle.apiConnectorCredentials.isNotEmpty() || bundle.connectorCredentials.isNotEmpty() ||
            bundle.mailCredentials.isNotEmpty() || bundle.cloudDriveCredentials.isNotEmpty() ||
            bundle.a2aBearerTokens.isNotEmpty() || bundle.a2aInboundToken != null
        if ((model && BackupModuleId.MODELS_AND_CREDENTIALS !in modules) ||
            (skills && BackupModuleId.SKILLS_AND_MCP !in modules) ||
            (bundle.plugin2Secrets.isNotEmpty() && BackupModuleId.NEXO_PLUGINS !in modules)
        ) throw NexoBackupException("备份包含不属于所选模块的凭据")
    }
}
