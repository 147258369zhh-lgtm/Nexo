package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.ConversationContextCheckpointEntity
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.ConversationStateEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.provider.BuiltinProviders
import io.github.mangi.nexo.data.provider.OfficialModelCatalog
import io.github.mangi.nexo.agent.roleplay.CharacterCardCodec
import io.github.mangi.nexo.agent.roleplay.RoleplayBinding
import io.github.mangi.nexo.data.model.RoleplayMessageLink
import io.github.mangi.nexo.data.model.RoleplayMessageState
import io.github.mangi.nexo.data.model.RoleplayReplyRevision
import io.github.mangi.nexo.agent.roleplay.UserPersona
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Base64
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NexoBackupRepositoryTest {
    @Test
    fun modelRoleBindingsRoundTripWithoutChangingProviderSecrets() = runBlocking {
        ProviderRepository.addProvider(OpenAiCompatibleProviderSetting(
            id = "role-provider", name = "角色提供商", baseUrl = "https://example.invalid/v1",
            models = listOf(
                io.github.mangi.nexo.data.model.Model(id = "role-aux", modelId = "aux", displayName = "辅助"),
                io.github.mangi.nexo.data.model.Model(id = "role-compact", modelId = "compact", displayName = "压缩"),
                io.github.mangi.nexo.data.model.Model(id = "role-memory", modelId = "memory", displayName = "记忆"),
                io.github.mangi.nexo.data.model.Model(id = "role-learning", modelId = "learning", displayName = "自学习"),
                io.github.mangi.nexo.data.model.Model(id = "role-transcript", modelId = "transcript", displayName = "语音整理"),
            ),
        ))
        val expected = ModelRoleSettings(
            auxiliaryProviderId = "role-provider", auxiliaryModelId = "role-aux",
            compactionProviderId = "role-provider", compactionModelId = "role-compact",
            memoryProviderId = "role-provider", memoryModelId = "role-memory",
            learningProviderId = "role-provider", learningModelId = "role-learning",
            transcriptProviderId = "role-provider", transcriptModelId = "role-transcript",
        )
        SettingsDataStore.setModelRoleSettings(expected)

        val output = ByteArrayOutputStream()
        NexoBackupRepository.export(context, output)
        SettingsDataStore.setModelRoleSettings(ModelRoleSettings())
        NexoBackupRepository.import(context, ByteArrayInputStream(output.toByteArray()))

        assertEquals(expected, SettingsDataStore.modelRoleSettings())
    }

    @Test
    fun legacyModelOnlyBackupCannotReplaceLocalPermissionOrDeleteMcpContinuations() = runBlocking {
        val output = ByteArrayOutputStream()
        NexoBackupRepository.export(context, output, setOf(NexoBackupContent.MODELS))
        val legacy = org.json.JSONObject(output.toString(Charsets.UTF_8.name()))
        assertFalse(legacy.has("agentPermissionMode"))
        legacy.put("agentPermissionMode", "FULL_ACCESS")
        SettingsDataStore.setAgentPermissionMode(AgentPermissionMode.MANUAL_APPROVAL)
        val marker = java.io.File(context.noBackupFilesDir, "mcp-continuations/test.model-only")
        marker.parentFile?.mkdirs()
        marker.writeText("pending")
        try {
            NexoBackupRepository.import(context, ByteArrayInputStream(legacy.toString().toByteArray()))
            assertEquals(AgentPermissionMode.MANUAL_APPROVAL, SettingsDataStore.agentPermissionMode())
            assertEquals("pending", marker.readText())
        } finally { marker.delete() }
    }

    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        NexoDatabase.closeForTests()
        context.deleteDatabase("nexo.db")
        SettingsDataStore.init(context)
        runBlocking {
            SettingsDataStore.setSelection(null, null)
            SettingsDataStore.setOfficialModelCatalogRevision(0)
        }
        ProviderRepository.init(context, testProviderApiKeyCipher())
        AgentMemoryRepository.init(context)
    }

    @Test
    fun memoryOnlyBackupPreservesModelsChatsAndCredentials() = runBlocking {
        val dao = NexoDatabase.get(context).conversationDao()
        dao.insertConversations(listOf(ConversationEntity("keep", "保留会话", false, createdAt = 1, updatedAt = 1)))
        AgentMemoryRepository.replaceAll("要恢复的记忆")
        val originalProviders = NexoDatabase.get(context).providerDao().providers()
        val output = ByteArrayOutputStream()
        NexoBackupRepository.export(context, output, setOf(NexoBackupContent.MEMORY))
        AgentMemoryRepository.replaceAll("已变更记忆")
        var credentialCalls = 0
        val summary = NexoBackupRepository.import(context, ByteArrayInputStream(output.toByteArray()), forgetCredentials = { credentialCalls++ })
        assertEquals(setOf(NexoBackupContent.MEMORY), summary.includedContents)
        assertEquals("要恢复的记忆", AgentMemoryRepository.snapshot().content)
        assertEquals(1, dao.conversationIdentities().size)
        assertEquals(originalProviders, NexoDatabase.get(context).providerDao().providers())
        assertEquals(0, credentialCalls)
    }

    @Test
    fun encryptedSelectiveJsonCanBeInspectedAndRestoredWithFullBackupEntryPoint() = runBlocking {
        AgentMemoryRepository.replaceAll("加密记忆")
        val output = ByteArrayOutputStream()
        val exportPhases = mutableListOf<String>()
        NexoBackupOperations.export(
            context,
            output,
            "password",
            NexoBackupOptions(NexoBackupFormat.JSON, setOf(NexoBackupContent.MEMORY)),
        ) { exportPhases += it.phase }
        assertTrue(exportPhases.contains("prepare_export"))
        org.junit.Assert.assertEquals("export_complete", exportPhases.last())

        val inspectPhases = mutableListOf<String>()
        val preview = NexoFullBackupArchive.inspect(
            context,
            ByteArrayInputStream(output.toByteArray()),
            "password",
            onPhase = inspectPhases::add,
        )
        assertTrue(preview.encrypted)
        assertFalse(preview.fullArchive)
        assertFalse(preview.restartRequired)
        assertTrue("verify_file" in inspectPhases)
        org.junit.Assert.assertEquals("inspect_complete", inspectPhases.last())
        AgentMemoryRepository.replaceAll("已改变")
        NexoFullBackupArchive.import(context, ByteArrayInputStream(output.toByteArray()), "password")
        assertEquals("加密记忆", AgentMemoryRepository.snapshot().content)
        assertTrue(runCatching { NexoFullBackupArchive.import(context, ByteArrayInputStream(output.toByteArray()), "wrong") }.isFailure)
        assertEquals("加密记忆", AgentMemoryRepository.snapshot().content)
    }

    @Test
    fun oauthBackupPreservesConnectionModeButCannotRestoreSecretThroughApiKey() = runBlocking {
        ProviderRepository.addProvider(OpenAiCompatibleProviderSetting(
            id = "oauth-backup", name = "订阅", baseUrl = "https://api.openai.com/v1",
            authMode = ProviderAuthModes.OPENAI_CHATGPT,
        ))
        val dao = NexoDatabase.get(context).providerDao()
        val stored = requireNotNull(dao.providerById("oauth-backup")).provider
        val output = ByteArrayOutputStream()
        NexoBackupRepository.export(context, output)
        val raw = output.toString(Charsets.UTF_8.name())
        val exported = Json.decodeFromString<NexoBackupDocument>(raw)
        assertEquals(ProviderAuthModes.OPENAI_CHATGPT,
            exported.providers.single { it.provider.id == "oauth-backup" }.provider.authMode)

        val imported = NexoBackupDocument(exportedAt = 0, providers = listOf(
            NexoBackupProvider(stored.copy(apiKey = "fixture-secret-from-backup")),
        ))
        NexoBackupRepository.import(context, ByteArrayInputStream(Json.encodeToString(imported).toByteArray()))
        val restored = requireNotNull(dao.providerById("oauth-backup")).provider
        assertEquals(ProviderAuthModes.OPENAI_CHATGPT, restored.authMode)
        assertEquals("", restored.apiKeyCiphertext)
    }

    @Test
    fun providerApiKeyOnlyTravelsInEncryptedExportAndReencryptsOnLegacyImport() = runBlocking {
        val sourceCipher = ProviderApiKeyCipher { SecretKeySpec(ByteArray(32) { 1 }, "AES") }
        val targetCipher = ProviderApiKeyCipher { SecretKeySpec(ByteArray(32) { 2 }, "AES") }
        val id = "backup-api-provider"
        val key = "credential-fixture-private"
        val dao = NexoDatabase.get(context).providerDao()
        ProviderRepository.addProvider(OpenAiCompatibleProviderSetting(
            id = id, name = "Backup API provider", baseUrl = "https://example.invalid/v1",
        ))
        val row = requireNotNull(dao.providerById(id)).provider
        val sourceCiphertext = sourceCipher.encrypt(id, key)
        assertEquals(1, dao.setApiKeyCiphertext(id, sourceCiphertext))

        val plain = ByteArrayOutputStream()
        NexoBackupRepository.export(context, plain, setOf(NexoBackupContent.MODELS), providerKeyCipher = sourceCipher)
        val plainText = plain.toString(Charsets.UTF_8.name())
        assertFalse(plainText.contains(key))
        assertFalse(plainText.contains(sourceCiphertext))
        assertTrue(NexoBackupOperations.requiresPassword(context, NexoBackupOptions(NexoBackupFormat.JSON, setOf(NexoBackupContent.MODELS))))
        val rejected = runCatching {
            NexoBackupRepository.export(context, ByteArrayOutputStream(), includeProviderApiKeys = true)
        }.exceptionOrNull()
        assertTrue(rejected is IllegalArgumentException)

        val encrypted = ByteArrayOutputStream()
        val output = NexoBackupEncryptedOutputStream(encrypted, "fixture password")
        NexoBackupRepository.export(context, output, setOf(NexoBackupContent.MODELS), includeProviderApiKeys = true, providerKeyCipher = sourceCipher)
        output.finish()
        assertFalse(encrypted.toString(Charsets.ISO_8859_1.name()).contains(key))
        val restoredSummary = NexoFullBackupArchive.import(
            context, ByteArrayInputStream(encrypted.toByteArray()), "fixture password", providerKeyCipher = targetCipher,
        )
        assertTrue(restoredSummary.encrypted)
        val restored = requireNotNull(dao.providerById(id)).provider
        assertEquals("", restored.apiKey)
        assertEquals(key, targetCipher.decrypt(id, restored.apiKeyCiphertext))
        assertTrue(runCatching { sourceCipher.decrypt(id, restored.apiKeyCiphertext) }.isFailure)

        val legacy = NexoBackupDocument(exportedAt = 0, includedContents = setOf(NexoBackupContent.MODELS), providers = listOf(
            NexoBackupProvider(row.copy(apiKey = "legacy-key-fixture")),
        ))
        NexoBackupRepository.import(context, ByteArrayInputStream(Json.encodeToString(legacy).toByteArray()), providerKeyCipher = targetCipher)
        val restoredLegacy = requireNotNull(dao.providerById(id)).provider
        assertEquals("", restoredLegacy.apiKey)
        assertEquals("legacy-key-fixture", targetCipher.decrypt(id, restoredLegacy.apiKeyCiphertext))
    }

    @Test
    fun exportAndImportRoundTripsScopedMemoryAlongsideGlobalMemory() = runBlocking {
        AgentMemoryRepository.replaceAll("全局偏好")
        val project = AgentMemoryScope.project("project-backup")
        AgentMemoryRepository.replaceAll(project, "项目上下文")
        val output = ByteArrayOutputStream()
        NexoBackupRepository.export(context, output)
        val exported = Json.decodeFromString<NexoBackupDocument>(output.toString(Charsets.UTF_8.name()))
        assertEquals("项目上下文", exported.memoryScopes.single { it.id == "project-backup" }.content)

        AgentMemoryRepository.replaceAll("已改动")
        AgentMemoryRepository.clearScopedScopes()
        NexoBackupRepository.import(context, ByteArrayInputStream(output.toByteArray()))
        assertEquals("全局偏好", AgentMemoryRepository.snapshot().content)
        assertEquals("项目上下文", AgentMemoryRepository.snapshot(project).content)
    }

    @Test
    fun oauthRestoreActivatesConnectionAfterCleanupAndRemembersItsModelWhileRequiringLogin() = runBlocking {
        val provider = OpenAiCompatibleProviderSetting(
            id = "oauth-restore", name = "原连接", baseUrl = "https://api.openai.com/v1",
            authMode = ProviderAuthModes.OPENAI_CHATGPT,
            models = listOf(Model(id = "oauth-restored-model", modelId = "fixture-model", displayName = "测试模型")),
        )
        ProviderRepository.addProvider(provider)
        val dao = NexoDatabase.get(context).providerDao()
        val stored = requireNotNull(dao.providerById(provider.id))
        val document = NexoBackupDocument(
            exportedAt = 0,
            providers = listOf(NexoBackupProvider(stored.provider.copy(name = "导入连接"), stored.models)),
            selectedProviderId = provider.id,
            selectedModelId = provider.models.single().id,
        )
        var committed = false
        val credentials = mutableMapOf(provider.id to "fixture-existing-credential")
        NexoBackupRepository.import(
            context, ByteArrayInputStream(Json.encodeToString(document).toByteArray()),
            onCommitted = { committed = true },
            forgetCredentials = { id ->
                assertTrue(committed)
                val pending = runBlocking { requireNotNull(dao.providerById(provider.id)).provider }
                assertEquals("导入连接", pending.name)
                assertEquals(ProviderAuthModes.API_KEY, pending.authMode)
                assertFalse(pending.isEnabled)
                assertEquals("", pending.apiKey)
                credentials.remove(id)
            },
        )

        assertTrue(credentials.isEmpty())
        val restored = requireNotNull(dao.providerById(provider.id)).provider
        assertEquals(ProviderAuthModes.OPENAI_CHATGPT, restored.authMode)
        assertTrue(restored.isEnabled)
        assertEquals(provider.models.single().id, SettingsDataStore.selectedModelIdForProvider(provider.id))
        assertEquals(provider.id, SettingsDataStore.settings().selectedProviderId)
        assertEquals(provider.models.single().id, SettingsDataStore.settings().selectedModelId)
    }

    @Test
    fun cleanupFailureReportsCommittedDataAndLeavesImportedOAuthConnectionsUnableToAuthenticate() = runBlocking {
        val provider = OpenAiCompatibleProviderSetting(
            id = "oauth-cleanup-failure", name = "原连接", baseUrl = "https://api.openai.com/v1",
            authMode = ProviderAuthModes.OPENAI_CHATGPT,
        )
        ProviderRepository.addProvider(provider)
        AgentMemoryRepository.replaceAll("旧记忆")
        val dao = NexoDatabase.get(context).providerDao()
        val stored = requireNotNull(dao.providerById(provider.id))
        val document = NexoBackupDocument(exportedAt = 0, memoryMd = "导入记忆", providers = listOf(
            NexoBackupProvider(stored.provider.copy(name = "导入连接")),
        ))
        var committed = false
        val failure = runCatching {
            NexoBackupRepository.import(
                context, ByteArrayInputStream(Json.encodeToString(document).toByteArray()),
                onCommitted = { committed = true },
                forgetCredentials = { throw java.io.IOException("fixture cleanup failure") },
            )
        }.exceptionOrNull()

        assertTrue(committed)
        assertTrue(failure is IllegalStateException)
        assertTrue(failure?.message.orEmpty().contains("数据已导入"))
        assertTrue(failure?.message.orEmpty().contains("保持停用"))
        val restored = requireNotNull(dao.providerById(provider.id)).provider
        assertEquals("导入连接", restored.name)
        assertEquals(ProviderAuthModes.API_KEY, restored.authMode)
        assertFalse(restored.isEnabled)
        assertEquals("", restored.apiKey)
        assertEquals("导入记忆", AgentMemoryRepository.snapshot().content)
    }

    @Test
    fun cancellationAfterCommitStillFinishesCredentialCleanupAndConnectionActivation() = runBlocking {
        val provider = OpenAiCompatibleProviderSetting(
            id = "oauth-commit-cancel", name = "订阅", baseUrl = "https://api.openai.com/v1",
            authMode = ProviderAuthModes.OPENAI_CHATGPT,
        )
        ProviderRepository.addProvider(provider)
        val dao = NexoDatabase.get(context).providerDao()
        val stored = requireNotNull(dao.providerById(provider.id))
        val document = NexoBackupDocument(exportedAt = 0, providers = listOf(NexoBackupProvider(stored.provider)))
        var committed = false
        val cleared = mutableListOf<String>()
        val operation = launch {
            val importJob = coroutineContext.job
            NexoBackupRepository.import(
                context, ByteArrayInputStream(Json.encodeToString(document).toByteArray()),
                onCommitted = { committed = true; importJob.cancel() },
                forgetCredentials = { cleared += it },
            )
        }
        operation.join()

        assertTrue(operation.isCancelled)
        assertTrue(committed)
        assertTrue(provider.id in cleared)
        assertEquals(ProviderAuthModes.OPENAI_CHATGPT, requireNotNull(dao.providerById(provider.id)).provider.authMode)
    }

    @Test
    fun exportAndImportRestoresProvidersConversationsAndMemory() = runBlocking {
        ProviderRepository.ensureBuiltInsMerged()
        val provider = ProviderRepository.allProviders().first()
        SettingsDataStore.setSelection(provider.id, provider.models.first().id)
        AgentMemoryRepository.replaceAll("# 核心记忆\n喜欢 Kotlin")

        val conversation = ConversationEntity(
            id = "conversation-backup",
            title = "备份会话",
            thinkingEnabled = true,
            createdAt = 1L,
            updatedAt = 2L,
        )
        NexoDatabase.get(context).conversationDao().replaceAll(
            conversations = listOf(conversation),
            messages = listOf(
                ConversationMessageEntity(
                    id = "message-backup",
                    conversationId = conversation.id,
                    sortIndex = 0,
                    type = "user",
                    content = "保留这条消息",
                ),
            ),
            contextCheckpoints = listOf(
                ConversationContextCheckpointEntity(
                    conversationId = conversation.id,
                    historyJson = "[]",
                ),
            ),
            state = ConversationStateEntity(selectedConversationId = conversation.id),
        )

        val output = ByteArrayOutputStream()
        val exported = NexoBackupRepository.export(context, output)
        assertEquals(1, exported.conversationCount)
        assertTrue(exported.providerCount > 0)
        assertEquals("# 核心记忆\n喜欢 Kotlin", AgentMemoryRepository.snapshot().content)

        AgentMemoryRepository.replaceAll("changed")
        NexoDatabase.get(context).conversationDao().replaceAll(
            conversations = emptyList(),
            messages = emptyList(),
            contextCheckpoints = emptyList(),
            state = null,
        )

        val imported = NexoBackupRepository.import(
            context,
            ByteArrayInputStream(output.toByteArray()),
        )
        assertEquals(1, imported.conversationCount)
        assertEquals("# 核心记忆\n喜欢 Kotlin", AgentMemoryRepository.snapshot().content)
        assertEquals(
            "保留这条消息",
            NexoDatabase.get(context).conversationDao().messages().single().content,
        )
        val restoredSettings = SettingsDataStore.settings()
        assertEquals(provider.id, restoredSettings.selectedProviderId)
        assertEquals(provider.models.first().id, restoredSettings.selectedModelId)
        assertEquals(ModelSource.CATALOG, ProviderRepository.providerById(provider.id)?.models?.first()?.source)
    }

    @Test
    fun rejectsRetiredBackupFormatBeforeChangingData() = runBlocking {
        val dao = NexoDatabase.get(context).conversationDao()
        dao.insertConversations(listOf(ConversationEntity("preserved", "保留会话", false, createdAt = 1, updatedAt = 1)))
        val failure = runCatching {
            NexoBackupRepository.import(context,
                ByteArrayInputStream("""{"format":"retired-backup","schemaVersion":1,"exportedAt":0}""".toByteArray()),
            )
        }.exceptionOrNull()
        assertTrue(failure is NexoBackupException)
        assertTrue(failure?.message.orEmpty().contains("现有数据未更改"))
        assertEquals(listOf("preserved"), dao.conversationIdentities().map { it.id })
    }

    @Test
    fun roleplayBackupRestoresCardsPersonaAvatarMemoryAndLargeSessionMetadata() = runBlocking {
        CharacterRepository.initialize(context)
        val profile = CharacterRepository.create(CharacterCardCodec.create("角色").withEdits(description = "设定".repeat(40_000)))
        CharacterRepository.writeAvatar(profile.id, Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGMwdgn9DwADRgHM73L1cQAAAABJRU5ErkJggg==",
        )).let { CharacterRepository.save(profile.copy(avatarPath = it)) }
        CharacterRepository.savePersona(UserPersona("旅人", "来自远方"))
        CharacterMemoryRepository.replaceAll(context, profile.id, "# 剧情\n到过山中")
        val binding = CharacterRepository.binding(profile.id)
        val revisions = Json.encodeToString(RoleplayMessageState(
            links = mapOf("role-message" to RoleplayMessageLink("role-message")),
            revisions = mapOf("role-message" to RoleplayReplyRevision("原版", listOf("原版", "版本".repeat(40_000)), 1)),
        ))
        NexoDatabase.get(context).conversationDao().insertConversations(listOf(
            ConversationEntity("role-session", "剧情", false, roleplayJson = Json.encodeToString(binding),
                revisionsJson = revisions, createdAt = 1, updatedAt = 1),
        ))
        NexoDatabase.get(context).conversationDao().insertMessages(listOf(
            ConversationMessageEntity("role-message", "role-session", 0, "assistant", "版本".repeat(40_000)),
        ))
        val output = ByteArrayOutputStream()
        assertEquals(1, NexoBackupRepository.export(context, output).characterCount)
        CharacterRepository.save(profile.copy(card = profile.card.withEdits(description = "改动")))
        CharacterMemoryRepository.replaceAll(context, profile.id, "改动")
        CharacterRepository.savePersona(UserPersona("其他", ""))
        NexoBackupRepository.import(context, ByteArrayInputStream(output.toByteArray()))
        assertEquals("设定".repeat(40_000), CharacterRepository.get(profile.id)?.card?.description)
        assertEquals("旅人", CharacterRepository.persona().name)
        assertEquals("# 剧情\n到过山中", CharacterMemoryRepository.snapshot(context, profile.id).content)
        val row = NexoDatabase.get(context).conversationDao().conversationEntities().single()
        assertEquals(revisions, row.revisionsJson)
        val restoredBinding = Json.decodeFromString<RoleplayBinding>(row.roleplayJson)
        assertTrue(java.io.File(restoredBinding.avatarPath!!).isFile)
        assertEquals(CharacterRepository.get(profile.id)?.avatarPath, restoredBinding.avatarPath)
    }

    @Test
    fun versionOneBackupRemainsReadable() = runBlocking {
        val summary = NexoBackupRepository.inspect(context, ByteArrayInputStream(
            """{"format":"nexo-backup","schemaVersion":1,"exportedAt":0}""".toByteArray(),
        ))
        assertEquals(0, summary.characterCount)
    }

    @Test
    fun oldBackupReceivesOnlyModelsAddedAfterItsCatalogRevision() = runBlocking {
        ProviderRepository.ensureBuiltInsMerged()
        val providers = NexoDatabase.get(context).providerDao().providers().map { row ->
            val models = if (row.provider.id == BuiltinProviders.OPENAI_ID) {
                row.models.filterNot { it.modelId == "gpt-6.1-sol" }
            } else {
                row.models
            }
            NexoBackupProvider(row.provider, models)
        }
        val oldBackup = NexoBackupDocument(exportedAt = 0, providers = providers)
        NexoBackupRepository.import(context, ByteArrayInputStream(Json.encodeToString(oldBackup).toByteArray()))

        val restored = ProviderRepository.providerById(BuiltinProviders.OPENAI_ID)!!.models
        assertTrue(restored.any { it.modelId == "gpt-6-astra" })
        assertTrue(restored.none { it.modelId == "gpt-5.6-terra" })
        assertEquals(OfficialModelCatalog.CURRENT_REVISION, SettingsDataStore.officialModelCatalogRevision())
        assertEquals(ProviderAuthModes.API_KEY, ProviderRepository.providerById(BuiltinProviders.OPENAI_ID)?.authMode)
    }

    @Test
    fun currentBackupKeepsDeletionOfNewCatalogModel() = runBlocking {
        ProviderRepository.ensureBuiltInsMerged()
        val provider = ProviderRepository.providerById(BuiltinProviders.OPENAI_ID)!!
        val removed = provider.models.first { it.modelId == "gpt-6.1-sol" }
        ModelRepository.deleteModel(provider.id, removed.id)
        val output = ByteArrayOutputStream()
        NexoBackupRepository.export(context, output)
        val document = Json.decodeFromString<NexoBackupDocument>(output.toString(Charsets.UTF_8.name()))
        assertEquals(OfficialModelCatalog.CURRENT_REVISION, document.catalogRevision)

        NexoBackupRepository.import(context, ByteArrayInputStream(output.toByteArray()))

        assertTrue(ProviderRepository.providerById(provider.id)!!.models.none { it.modelId == removed.modelId })
        assertEquals(OfficialModelCatalog.CURRENT_REVISION, SettingsDataStore.officialModelCatalogRevision())
    }

    @Test
    fun memoryWriteFailureRollsBackDatabaseAndEarlierMemoryFiles() = runBlocking {
        CharacterRepository.initialize(context)
        ProviderRepository.addProvider(OpenAiCompatibleProviderSetting(
            id = "existing-provider", name = "原订阅", baseUrl = "https://api.openai.com/v1",
            authMode = ProviderAuthModes.OPENAI_CHATGPT,
        ))
        val first = CharacterRepository.create(CharacterCardCodec.create("原角色"))
        val blocked = CharacterRepository.create(CharacterCardCodec.create("阻塞角色"))
        CharacterMemoryRepository.replaceAll(context, first.id, "原剧情记忆")
        AgentMemoryRepository.replaceAll("原现实记忆")
        val database = NexoDatabase.get(context)
        val records = database.characterDao().characters().map { row ->
            if (row.id == first.id) row.copy(cardJson = CharacterCardCodec.encodeJson(first.card.withEdits(name = "备份角色"))) else row
        }
        val document = NexoBackupDocument(exportedAt = 0, memoryMd = "新的现实记忆",
            roleplay = CharacterBackupData(characters = records, assets = listOf(
                CharacterBackupAsset(first.id, memoryMd = "新的剧情记忆"),
                CharacterBackupAsset(blocked.id, memoryMd = "写入失败"),
            )),
        )
        val blocker = java.io.File(context.filesDir, "roleplay/${blocked.id}/memory")
        check(blocker.parentFile!!.mkdirs() || blocker.parentFile!!.isDirectory)
        blocker.writeText("阻止创建目录")
        val credentials = mutableMapOf("existing-provider" to "fixture-existing-credential")
        var committed = false
        try {
            var failed = false
            try {
                NexoBackupRepository.import(
                    context, ByteArrayInputStream(Json.encodeToString(document).toByteArray()),
                    onCommitted = { committed = true },
                    forgetCredentials = { credentials.remove(it) },
                )
            } catch (_: AgentMemoryException) {
                failed = true
            }
            assertTrue(failed)
            assertFalse(committed)
            assertEquals(mapOf("existing-provider" to "fixture-existing-credential"), credentials)
            assertEquals("原角色", CharacterRepository.get(first.id)?.card?.name)
            assertEquals("原剧情记忆", CharacterMemoryRepository.snapshot(context, first.id).content)
            assertEquals("原现实记忆", AgentMemoryRepository.snapshot().content)
        } finally {
            check(blocker.delete())
        }
    }

    @Test
    fun invalidRevisionBackupIsRejectedBeforeExistingConversationsAreChanged() = runBlocking {
        val dao = NexoDatabase.get(context).conversationDao()
        val original = ConversationEntity("original", "原会话", false, createdAt = 1, updatedAt = 1)
        dao.insertConversations(listOf(original))
        val invalidStates = listOf(
            "not-json",
            Json.encodeToString(RoleplayMessageState(
                links = mapOf("reply" to RoleplayMessageLink("reply")),
                revisions = mapOf("reply" to RoleplayReplyRevision("原版", listOf("原版"), 9)),
            )),
            Json.encodeToString(RoleplayMessageState(pendingRewrites = mapOf("run" to "outside-conversation"))),
        )
        invalidStates.forEach { revisions ->
            val document = NexoBackupDocument(exportedAt = 0,
                conversations = listOf(ConversationEntity("new", "导入会话", false, revisionsJson = revisions, createdAt = 1, updatedAt = 1)),
                messages = listOf(ConversationMessageEntity("reply", "new", 0, "assistant", "原版")),
            )
            var failed = false
            try {
                NexoBackupRepository.import(context, ByteArrayInputStream(Json.encodeToString(document).toByteArray()))
            } catch (_: NexoBackupException) {
                failed = true
            }
            assertTrue(failed)
            assertEquals(listOf("original"), dao.conversationEntities().map { it.id })
        }
    }
}
