package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.mangi.nexo.data.db.ConversationStateEntity
import io.github.mangi.nexo.data.model.ProviderAuthModes

/** Assemble host-owned memory and model settings with the streaming record validator. */
object NexoBackupValidation {
    suspend fun validate(
        staged: NexoBackupJsonStreams.StagedDocument<NexoBackupDocument>,
        characters: CharacterBackupStore<*>,
        memories: CharacterMemoryStore,
    ): NexoBackupSummary {
        val header = staged.header
        validateHeader(header)
        val counts = BackupRecordValidation.validate(
            staged = staged,
            includeChats = NexoBackupContent.CHATS in header.includedContents,
            selectedConversationId = header.conversationState?.selectedConversationId,
            roleplay = header.roleplay,
            characters = characters,
            memories = memories,
        )
        return NexoBackupSummary(
            providerCount = header.providers.size,
            modelCount = header.providers.sumOf { it.models.size },
            conversationCount = counts.conversations,
            messageCount = counts.messages,
            memoryBytes = header.memoryMd.toByteArray(Charsets.UTF_8).size,
            characterCount = header.roleplay?.characters?.size ?: 0,
            includedContents = header.includedContents,
            legacySource = false,
        )
    }

    private fun validateHeader(document: NexoBackupDocument) {
        document.approvalPreferences?.let { evidence ->
            if (NexoBackupContent.MODELS !in document.includedContents) throw NexoBackupException("审批证据与备份内容清单不一致")
            try { evidence.validate() } catch (failure: Exception) { throw NexoBackupException("审批证据备份无效", failure) }
        }
        if (document.includedContents.isEmpty() || document.schemaVersion < 8 && document.includedContents != NexoBackupContent.entries.toSet()) {
            throw NexoBackupException("备份内容选择无效")
        }
        if (NexoBackupContent.MODELS !in document.includedContents && (document.providers.isNotEmpty() || document.selectedModelId != null || document.selectedProviderId != null) ||
            NexoBackupContent.MEMORY !in document.includedContents && (document.memoryMd.isNotEmpty() || document.memoryScopes.isNotEmpty() || document.memoryEntries.isNotEmpty()) ||
            NexoBackupContent.CHATS !in document.includedContents && (document.roleplay != null || document.conversationState != null)) {
            throw NexoBackupException("备份内容与清单不一致")
        }
        if (document.format != NexoBackupDocument.FORMAT) throw NexoBackupException("此备份格式不受支持；现有数据未更改。")
        if (document.schemaVersion !in 1..NexoBackupDocument.SCHEMA_VERSION) {
            throw NexoBackupException("不支持的 Nexo 备份版本：${document.schemaVersion}")
        }
        if (document.catalogRevision < 0) throw NexoBackupException("备份中的模型目录版本无效")
        val providerIds = document.providers.map { it.provider.id }
        if (providerIds.size != providerIds.toSet().size || providerIds.any(String::isBlank)) {
            throw NexoBackupException("备份中的模型提供商存在重复或无效 ID")
        }
        val modelIds = document.providers.flatMap { provider ->
            if (provider.provider.authMode != ProviderAuthModes.API_KEY &&
                !ProviderAuthModes.isOAuth(provider.provider.authMode)
            ) throw NexoBackupException("备份中的服务商认证方式不受支持")
            val ids = provider.models.map { it.id }
            if (ids.size != ids.toSet().size || ids.any(String::isBlank)) throw NexoBackupException("备份中的模型存在重复或无效 ID")
            if (provider.models.any { it.providerId != provider.provider.id }) throw NexoBackupException("备份中的模型与提供商不匹配")
            provider.models.map { it.id to provider.provider.id }
        }
        if (modelIds.size != modelIds.map { it.first }.toSet().size) throw NexoBackupException("备份中的模型 ID 重复")
        if (document.selectedProviderId != null && document.selectedProviderId !in providerIds) {
            throw NexoBackupException("备份中的当前提供商不存在")
        }
        val selectedModel = document.selectedModelId?.let { id -> modelIds.firstOrNull { it.first == id } }
        if (document.selectedModelId != null && selectedModel == null) throw NexoBackupException("备份中的当前模型不存在")
        if (selectedModel != null && selectedModel.second != document.selectedProviderId) {
            throw NexoBackupException("备份中的当前模型与提供商不匹配")
        }
        if (document.conversationState != null && document.conversationState.id != ConversationStateEntity.SINGLETON_ID) {
            throw NexoBackupException("备份中的会话状态无效")
        }
        if (document.memoryMd.toByteArray(Charsets.UTF_8).size > 1024 * 1024) throw NexoBackupException("MEMORY.md 超过 1 MiB 限制")
        val scopeKeys = mutableSetOf<String>()
        document.memoryScopes.forEach { scope ->
            val parsed = AgentMemoryScope.fromPath(scope.type, scope.id)
                ?: throw NexoBackupException("备份中的记忆作用域无效")
            if (!scopeKeys.add(parsed.key)) throw NexoBackupException("备份中的记忆作用域重复")
            if (scope.content.toByteArray(Charsets.UTF_8).size > AgentMemoryStore.MAX_FILE_BYTES) {
                throw NexoBackupException("备份中的作用域记忆超过 1 MiB 限制")
            }
        }
        if (document.memoryEntries.size > 10000) throw NexoBackupException("记忆条目过多")
        val memoryIds = mutableSetOf<String>()
        document.memoryEntries.forEach { entry ->
            runCatching { io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy.parseScope(entry.scope) }
                .getOrElse { throw NexoBackupException("记忆条目作用域无效") }
            val validPayload = if (entry.status == "forgotten") {
                entry.topic.isEmpty() && entry.content.isEmpty() && entry.evidence.isEmpty() && entry.source.isEmpty() &&
                    entry.expiresAt == null && entry.conflictIds.isEmpty() && entry.supersedes.isEmpty()
            } else {
                // Older releases could prefix an audit summary to a 600-character excerpt.
                entry.topic.isNotBlank() && entry.topic.length <= 100 && entry.content.trim().length in 1..1200 && entry.evidence.length <= 800
            }
            if (!memoryIds.add(entry.id) || !entry.id.matches(Regex("[A-Za-z0-9_-]{1,128}")) ||
                entry.layer !in setOf("core", "project", "task", "long_term", "working", "other") ||
                entry.status !in setOf(
                    "pending", "butler_review", "butler_approved", "confirmed",
                    "active", "conflict", "rejected", "archived", "superseded", "forgotten",
                ) || !validPayload ||
                !entry.fingerprint.matches(Regex("[a-f0-9]{64}")) ||
                entry.source.length > 256 || entry.createdAt < 0 || entry.updatedAt < entry.createdAt ||
                !entry.confidence.isFinite() || entry.confidence !in 0.0..1.0 ||
                entry.expiresAt?.let { it < entry.createdAt } == true || entry.conflictIds.length > 16000 || entry.supersedes.length > 16000) {
                throw NexoBackupException("备份中的记忆条目无效")
            }
        }
    }
}
