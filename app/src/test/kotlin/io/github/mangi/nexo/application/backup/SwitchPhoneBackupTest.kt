package io.github.mangi.nexo.application.backup

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.agent.capability.UnifiedSecretCustodian
import io.github.mangi.nexo.agent.connector.CloudDrive115
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.CloudDriveProvider
import io.github.mangi.nexo.agent.connector.CloudDriveToken
import io.github.mangi.nexo.agent.connector.ConnectorCredentialAliases
import io.github.mangi.nexo.agent.connector.MailConnection
import io.github.mangi.nexo.agent.connector.MailDirectory
import io.github.mangi.nexo.agent.connector.MailLogin
import io.github.mangi.nexo.agent.connector.SavedConnectorConfig
import io.github.mangi.nexo.agent.mcp.McpOAuthBinding
import io.github.mangi.nexo.agent.mcp.McpOAuthCredentialStore
import io.github.mangi.nexo.agent.mcp.McpOAuthProvider
import io.github.mangi.nexo.agent.mcp.NEXO_MCP_OAUTH_REDIRECT_URI
import io.github.mangi.nexo.agent.mcp.mcpOAuthHttpsUrl
import io.github.mangi.nexo.agent.mcp.oauthCredential
import io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseRepository
import io.github.mangi.nexo.agent.plugin2.MiniAppStorageEngine
import io.github.mangi.nexo.agent.plugin2.Plugin2SecretStore
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.db.toEntity
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.McpSecretStore
import io.github.mangi.nexo.data.repository.NexoBackupEncryptedInputStream
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupJsonStreams
import io.github.mangi.nexo.data.repository.NexoFullBackupArchive
import io.github.mangi.nexo.data.repository.ProviderApiKeyCipher
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.testProviderApiKeyCipher
import io.github.mangi.nexo.fork.a2a.A2ASecretStore
import io.github.mangi.nexo.fork.jobs.JobLeaseEntity
import io.github.mangi.nexo.fork.jobs.JobRecordEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskDefinitionEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskLeaseEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskRunEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskRunKind
import io.github.mangi.nexo.fork.tasks.AgentTaskState
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.MediaArtifactStore
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import io.github.mangi.nexo.storage.NexoCoreDatabase
import io.github.mangi.nexo.storage.NotebookExport
import io.github.mangi.nexo.agent.browser.BrowserBookmarksStore
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.ProcessOwnership
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SwitchPhoneBackupTest {
    private val sourcePluginKey = SecretKeySpec(ByteArray(32) { 61 }, "AES")
    private val destinationPluginKey = SecretKeySpec(ByteArray(32) { 62 }, "AES")
    private fun pluginStore(destination: Boolean = false) =
        Plugin2SecretStore(context) { if (destination) destinationPluginKey else sourcePluginKey }

    private fun pluginStores(cipher: ProviderApiKeyCipher, destination: Boolean = false) =
        BackupSecretStores.default(context, cipher, pluginStore(destination))

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val stagingKey = SecretKeySpec(ByteArray(32) { (it + 11).toByte() }, "AES")

    @Before
    fun setUp() {
        SwitchPhoneRestoreRollback.beforeSnapshotUnitCopy = null
        DatabaseRegistry.deleteAllForTests(context)
        File(context.filesDir, MediaArtifactStore.MEDIA_DIR_NAME).deleteRecursively()
        File(context.dataDir, NexoRestoreLock.CONTROL_DIR_NAME).deleteRecursively()
        File(context.noBackupFilesDir, SwitchPhoneModuleLayout.MCP_OAUTH_DIR_NAME).deleteRecursively()
        listOf(
            "local_models", "terminal-user", "terminal", "plugin2", "memory", "learning", "browser",
            "skills", "capability-center", "linux-environment", "nexo_app_control", "workflow-state",
        ).forEach { File(context.filesDir, it).deleteRecursively() }
        listOf(
            "nexo_plugin2_secrets", "nexo_plugin2_prefs", "nexo_plugin2_state", "nexo_agent_preferences",
            "nexo_connector_configs", "nexo_a2a_secrets", "nexo_a2a_inbound",
            McpSecretStore.PREFERENCES_NAME, McpSecretStore.PROTECTED_PREFERENCES_NAME,
        ).forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        SettingsDataStore.init(context)
        runBlocking { SettingsDataStore.setSelection(null, null) }
        ProviderRepository.init(context, testProviderApiKeyCipher())
        AgentMemoryRepository.init(context)
        AgentMemoryRepository.replaceAll("")
    }

    @After
    fun tearDown() {
        SwitchPhoneRestoreRollback.beforeSnapshotUnitCopy = null
        File(context.dataDir, NexoRestoreLock.CONTROL_DIR_NAME).deleteRecursively()
        File(context.noBackupFilesDir, SwitchPhoneModuleLayout.MCP_OAUTH_DIR_NAME).deleteRecursively()
        listOf(
            "nexo_connector_configs", "nexo_a2a_secrets", "nexo_a2a_inbound",
            McpSecretStore.PREFERENCES_NAME, McpSecretStore.PROTECTED_PREFERENCES_NAME,
        ).forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun fastScannerReportsAllEightModulesSecretFlagsAndExcludedHeavyArtifacts() = runBlocking {
        val sourceCipher = ProviderApiKeyCipher { SecretKeySpec(ByteArray(32) { 1 }, "AES") }
        ProviderRepository.addProvider(
            OpenAiCompatibleProviderSetting(id = "scan-prov", name = "Scan Provider", baseUrl = "https://example.invalid/v1"),
        )
        NexoDatabase.get(context).providerDao().setApiKeyCiphertext("scan-prov", sourceCipher.encrypt("scan-prov", "sk-secret-scan"))
        NexoDatabase.get(context).conversationDao().insertConversations(
            listOf(ConversationEntity("scan-conv", "Scan chat", false, createdAt = 1L, updatedAt = 2L)),
        )
        AgentMemoryRepository.replaceAll("# Core memory\nSwitch-phone scan fixture")
        assertTrue(pluginStore().set("demo.plugin", "api_token", "plugin-secret-token"))

        val linuxImg = File(context.filesDir, "terminal-user/proot/ubuntu/usr/lib/libc.so").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(4096) { 0x55 })
        }
        val llmWeight = File(context.filesDir, "local_models/models/qwen-3b.gguf").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(8192) { 0x77 })
        }
        val modelIndex = File(context.filesDir, "local_models/index-v1.json").apply {
            parentFile!!.mkdirs()
            writeText("""{"version":1,"models":[]}""")
        }
        val workspaceFile = File(TerminalPrivateStorage.workspace(context.filesDir), "notes.md").apply {
            parentFile!!.mkdirs()
            writeText("workspace document")
        }

        val startMs = System.currentTimeMillis()
        val report = SwitchPhoneBackupScanner.scan(context)
        val elapsedMs = System.currentTimeMillis() - startMs

        assertEquals(8, report.modules.size)
        assertTrue("Scanner should complete quickly, elapsed=${elapsedMs}ms", elapsedMs < 5_000L)
        assertEquals(linuxImg.length(), report.excludedLinuxBytes)
        assertEquals(llmWeight.length(), report.excludedLocalModelBytes)
        assertEquals(linuxImg.length() + llmWeight.length(), report.totalExcludedBytes)

        assertTrue(report.module(BackupModuleId.MODELS_AND_CREDENTIALS)!!.hasSecrets)
        assertTrue(report.module(BackupModuleId.NEXO_PLUGINS)!!.hasSecrets)
        assertFalse(report.module(BackupModuleId.CONVERSATIONS_AND_BRANCHES)!!.hasSecrets)
        assertFalse(report.module(BackupModuleId.WORKSPACE_FILES)!!.hasSecrets)
        assertTrue(report.module(BackupModuleId.CONVERSATIONS_AND_BRANCHES)!!.itemCount >= 1)
        assertTrue(report.module(BackupModuleId.WORKSPACE_FILES)!!.itemCount >= 1)
        assertTrue(report.requiresPassword(setOf(BackupModuleId.MODELS_AND_CREDENTIALS)))
        assertFalse(report.requiresPassword(setOf(BackupModuleId.CONVERSATIONS_AND_BRANCHES, BackupModuleId.WORKSPACE_FILES)))
        assertTrue(modelIndex.isFile && workspaceFile.isFile)
    }

    @Test
    fun archiveContainsZeroRawDatabaseFilesZeroLinuxRootfsAndZeroModelWeights() = runBlocking {
        NexoDatabase.get(context).conversationDao().insertConversations(
            listOf(ConversationEntity("c1", "Chat 1", false, createdAt = 1L, updatedAt = 1L)),
        )
        // Seed Linux rootfs, local model weights + config manifest, linux-environment manifest, and Plugin2 miniapp.db
        File(context.filesDir, "terminal-user/proot/ubuntu/bin/bash").apply { parentFile!!.mkdirs(); writeText("elf-binary") }
        File(context.filesDir, "local_models/index-v1.json").apply { parentFile!!.mkdirs(); writeText("""{"models":[{"id":"qwen"}]}""") }
        File(context.filesDir, "local_models/models/qwen.gguf").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(2048) { 1 }) }
        File(context.filesDir, "local_models/downloads/pending.part").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(1024) { 2 }) }
        File(context.filesDir, "linux-environment/sources.json").apply { parentFile!!.mkdirs(); writeText("""{"mirror":"default"}""") }
        val miniAppEngine = MiniAppStorageEngine(File(context.filesDir, "plugin2/data"))
        miniAppEngine.kvSet("com.example.mini", "greeting", "hello-miniapp")
        miniAppEngine.closeAll()
        File(context.noBackupFilesDir, "plugin2-local-approvals/v2-abc").apply { parentFile!!.mkdirs(); writeText("local-only") }

        val archive = ByteArrayOutputStream()
        SwitchPhoneBackupExporter.export(context, archive, selectedModules = BackupModuleId.ALL, password = null)

        val entryNames = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(archive.toByteArray())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entryNames += entry.name
                zip.closeEntry()
            }
        }
        assertTrue("Manifest must exist", SWITCH_MANIFEST_ENTRY in entryNames)
        assertTrue("Zero .db/.wal/.shm entries allowed: $entryNames", entryNames.none {
            it.endsWith(".db") || it.endsWith("-wal") || it.endsWith("-shm") || it.endsWith("-journal")
        })
        assertTrue("Zero Linux rootfs entries allowed", entryNames.none { "proot/" in it || "rootfs/" in it })
        assertTrue("Zero local LLM weight binaries allowed", entryNames.none {
            it.contains("qwen.gguf") || it.contains("pending.part") || it.contains("local_models/models/")
        })
        assertTrue("Zero local plugin approvals allowed", entryNames.none { "plugin2-local-approvals" in it })
        assertTrue("Local model index manifest must travel", "resources/models_and_credentials/local_models/index-v1.json" in entryNames)
        assertTrue("Linux config manifest must travel", "resources/app_settings/linux-environment/sources.json" in entryNames)
        assertTrue("Plugin logical payload must exist", "modules/nexo_plugins.json" in entryNames)
    }

    @Test
    fun secretSelectionEnforcesPasswordStreamsAesGcmAndLeavesZeroPlaintextTempFiles() = runBlocking {
        val secretKey = "SUPER_SECRET_PROVIDER_KEY_999"
        val pluginSecret = "SUPER_SECRET_PLUGIN_TOKEN_777"
        val sourceCipher = ProviderApiKeyCipher { SecretKeySpec(ByteArray(32) { 3 }, "AES") }
        ProviderRepository.addProvider(
            OpenAiCompatibleProviderSetting(id = "enc-prov", name = "Encrypted", baseUrl = "https://example.invalid/v1"),
        )
        NexoDatabase.get(context).providerDao().setApiKeyCiphertext("enc-prov", sourceCipher.encrypt("enc-prov", secretKey))
        assertTrue(pluginStore().set("com.demo.p", "token", pluginSecret))
        File(TerminalPrivateStorage.workspace(context.filesDir), "public.txt").apply {
            parentFile!!.mkdirs()
            writeText("non-secret workspace")
        }

        // Plaintext export of secret-bearing modules MUST fail without writing bytes
        val deniedOut = ByteArrayOutputStream()
        val denied = runCatching {
            SwitchPhoneBackupExporter.export(
                context, deniedOut, selectedModules = setOf(BackupModuleId.MODELS_AND_CREDENTIALS),
                password = null, providerKeyCipher = sourceCipher, secretStores = pluginStores(sourceCipher),
            )
        }.exceptionOrNull()
        assertTrue(denied is NexoBackupException)
        assertEquals(0, deniedOut.size())

        val deniedPlugin = runCatching {
            SwitchPhoneBackupExporter.export(
                context, ByteArrayOutputStream(), selectedModules = setOf(BackupModuleId.NEXO_PLUGINS),
                password = null, providerKeyCipher = sourceCipher, secretStores = pluginStores(sourceCipher),
            )
        }.exceptionOrNull()
        assertTrue(deniedPlugin is NexoBackupException)

        // Non-secret selection succeeds in BOTH plaintext and encrypted modes
        val plainNonSecret = ByteArrayOutputStream()
        val plainSummary = SwitchPhoneBackupExporter.export(
            context, plainNonSecret, selectedModules = setOf(BackupModuleId.WORKSPACE_FILES), password = null,
        )
        assertFalse(plainSummary.encrypted)
        assertTrue(plainNonSecret.size() > 0)

        val encNonSecret = ByteArrayOutputStream()
        val encSummary = SwitchPhoneBackupExporter.export(
            context, encNonSecret, selectedModules = setOf(BackupModuleId.WORKSPACE_FILES), password = "optional-password",
        )
        assertTrue(encSummary.encrypted)
        assertTrue(NexoBackupEncryptedInputStream.hasMagic(encNonSecret.toByteArray()))

        // Encrypted export of secret-bearing modules streams AES-GCM and leaves zero plaintext temp secret files
        val encryptedArchive = ByteArrayOutputStream()
        SwitchPhoneBackupExporter.export(
            context, encryptedArchive,
            selectedModules = setOf(BackupModuleId.MODELS_AND_CREDENTIALS, BackupModuleId.NEXO_PLUGINS),
            password = "strong-switch-password",
            providerKeyCipher = sourceCipher, secretStores = pluginStores(sourceCipher),
        )
        val rawArchiveStr = String(encryptedArchive.toByteArray(), Charsets.ISO_8859_1)
        assertFalse("Plaintext provider key must never appear in encrypted archive", rawArchiveStr.contains(secretKey))
        assertFalse("Plaintext plugin secret must never appear in encrypted archive", rawArchiveStr.contains(pluginSecret))
        assertNoPlaintextSecretOnDisk(secretKey, pluginSecret)
    }

    @Test
    fun selectiveRestorePreservesUnselectedModulesRootfsWeightsAndReencryptsDestinationKeystore() = runBlocking {
        val sourceCipher = ProviderApiKeyCipher { SecretKeySpec(ByteArray(32) { 4 }, "AES") }
        val targetCipher = ProviderApiKeyCipher { SecretKeySpec(ByteArray(32) { 5 }, "AES") }
        val providerSecret = "DEST_REENCRYPT_API_KEY_42"
        val pluginSecretVal = "DEST_REENCRYPT_PLUGIN_SECRET_88"

        // Seed selected modules: MODELS_AND_CREDENTIALS, CONVERSATIONS_AND_BRANCHES, NEXO_PLUGINS
        ProviderRepository.addProvider(
            OpenAiCompatibleProviderSetting(id = "mig-prov", name = "Mig Provider", baseUrl = "https://example.invalid/v1"),
        )
        NexoDatabase.get(context).providerDao().setApiKeyCiphertext("mig-prov", sourceCipher.encrypt("mig-prov", providerSecret))
        val mediaRef = requireNotNull(MediaArtifactStore.storeBytes(context, byteArrayOf(9, 8, 7, 6), "png"))
        NexoDatabase.get(context).conversationDao().insertConversations(
            listOf(ConversationEntity("mig-conv", "Original Chat", false, createdAt = 1L, updatedAt = 1L)),
        )
        NexoDatabase.get(context).conversationDao().insertMessages(
            listOf(ConversationMessageEntity("mig-msg", "mig-conv", 0, "user", "hello", imagesJson = """["$mediaRef"]""")),
        )
        File(context.filesDir, "local_models/index-v1.json").apply { parentFile!!.mkdirs(); writeText("""{"index":"v1-backup"}""") }
        val miniAppEngine = MiniAppStorageEngine(File(context.filesDir, "plugin2/data"))
        miniAppEngine.kvSet("com.nexo.test", "k1", "saved-miniapp-val")
        miniAppEngine.closeAll()
        assertTrue(pluginStore().set("com.nexo.test", "api", pluginSecretVal))

        // Seed unselected modules + heavy excluded files
        AgentMemoryRepository.replaceAll("OLD MEMORY")
        val workspaceFile = File(TerminalPrivateStorage.workspace(context.filesDir), "keep.md").apply {
            parentFile!!.mkdirs(); writeText("OLD WORKSPACE")
        }
        val linuxRootfs = File(context.filesDir, "terminal-user/proot/ubuntu/etc/os-release").apply {
            parentFile!!.mkdirs(); writeText("UBUNTU_LIVE_ROOTFS")
        }
        val localWeights = File(context.filesDir, "local_models/models/heavy.gguf").apply {
            parentFile!!.mkdirs(); writeText("HEAVY_WEIGHTS_LIVE")
        }

        // Export ONLY 3 modules
        val selected = setOf(
            BackupModuleId.MODELS_AND_CREDENTIALS,
            BackupModuleId.CONVERSATIONS_AND_BRANCHES,
            BackupModuleId.NEXO_PLUGINS,
        )
        val archive = ByteArrayOutputStream()
        SwitchPhoneBackupExporter.export(
            context, archive, selectedModules = selected, password = "switch-pass", providerKeyCipher = sourceCipher, secretStores = pluginStores(sourceCipher),
        )

        // Mutate BOTH selected and unselected modules on destination device
        NexoDatabase.get(context).providerDao().setApiKeyCiphertext("mig-prov", "")
        NexoDatabase.get(context).conversationDao().deleteConversations()
        File(context.filesDir, MediaArtifactStore.MEDIA_DIR_NAME).deleteRecursively()
        File(context.filesDir, "local_models/index-v1.json").writeText("""{"index":"live-dirty"}""")
        val dirtyMini = MiniAppStorageEngine(File(context.filesDir, "plugin2/data"))
        dirtyMini.kvSet("com.nexo.test", "k1", "dirty-val")
        dirtyMini.closeAll()
        assertTrue(pluginStore().set("com.nexo.test", "api", "dirty-secret"))
        assertEquals("dirty-secret", pluginStore().get("com.nexo.test", "api"))

        // Mutate unselected modules on destination — these MUST survive restore!
        AgentMemoryRepository.replaceAll("PRESERVED LIVE MEMORY")
        workspaceFile.writeText("PRESERVED LIVE WORKSPACE")

        // Stage restore with destination cipher
        val stagedSummary = NexoFullBackupArchive.import(
            context = context,
            input = ByteArrayInputStream(archive.toByteArray()),
            password = "switch-pass",
            providerKeyCipher = targetCipher, secretsWrapper = RestoreSecretsKeystoreWrapper { stagingKey },
        )
        assertTrue(stagedSummary.restartRequired)
        assertEquals(selected, stagedSummary.selectedModules)

        // Verify staged secrets are Keystore-wrapped `secrets.enc`, NEVER plaintext on disk!
        val secretsEnc = NexoRestoreLock.stagedSecretsFile(context)
        assertTrue("secrets.enc must be staged", secretsEnc.isFile)
        assertFalse("secrets.enc must not contain plaintext provider secret", secretsEnc.readBytes().toString(Charsets.ISO_8859_1).contains(providerSecret))
        assertFalse("secrets.enc must not contain plaintext plugin secret", secretsEnc.readBytes().toString(Charsets.ISO_8859_1).contains(pluginSecretVal))
        assertNoPlaintextSecretOnDisk(providerSecret, pluginSecretVal)

        // Apply on startup + re-encrypt secrets to destination Keystore
        DatabaseRegistry.closeAllForTests(context)
        assertTrue(NexoFullBackupArchive.applyPendingRestore(context))
        NexoFullBackupArchive.restorePortableSecretsAfterStartup(context, secretsWrapper = RestoreSecretsKeystoreWrapper { stagingKey }, secretStores = pluginStores(targetCipher, destination = true))

        // Selected modules restored!
        val restoredProvider = requireNotNull(NexoCoreDatabase.get(context).providerDao().providerById("mig-prov")).provider
        assertEquals(providerSecret, targetCipher.decrypt("mig-prov", restoredProvider.apiKeyCiphertext))
        assertTrue(runCatching { sourceCipher.decrypt("mig-prov", restoredProvider.apiKeyCiphertext) }.isFailure)
        assertEquals("Original Chat", NexoCoreDatabase.get(context).conversationDao().conversationEntities().single().title)
        assertTrue(MediaArtifactStore.readBytes(context, mediaRef)!!.contentEquals(byteArrayOf(9, 8, 7, 6)))
        assertEquals("""{"index":"v1-backup"}""", File(context.filesDir, "local_models/index-v1.json").readText())
        val restoredMini = MiniAppStorageEngine(File(context.filesDir, "plugin2/data"))
        assertEquals("saved-miniapp-val", restoredMini.kvGet("com.nexo.test", "k1"))
        restoredMini.closeAll()
        assertEquals(pluginSecretVal, pluginStore(destination = true).get("com.nexo.test", "api"))
        assertFalse("secrets.enc must be deleted after startup restore", secretsEnc.exists())

        // Unselected modules + Linux rootfs + local LLM weights preserved untouched!
        assertEquals("PRESERVED LIVE MEMORY", AgentMemoryRepository.snapshot().content)
        assertEquals("PRESERVED LIVE WORKSPACE", workspaceFile.readText())
        assertEquals("UBUNTU_LIVE_ROOTFS", linuxRootfs.readText())
        assertEquals("HEAVY_WEIGHTS_LIVE", localWeights.readText())
    }

    @Test
    fun rejectsTamperedShaWrongPasswordPathTraversalRawDbAndRollsBackInterruptedApply() = runBlocking {
        val workspaceFile = File(TerminalPrivateStorage.workspace(context.filesDir), "safe.txt").apply {
            parentFile!!.mkdirs(); writeText("archived-safe")
        }
        val encrypted = ByteArrayOutputStream()
        SwitchPhoneBackupExporter.export(
            context, encrypted, selectedModules = setOf(BackupModuleId.WORKSPACE_FILES), password = "right-password",
        )
        // Wrong password rejected
        assertTrue(
            runCatching {
                NexoFullBackupArchive.inspect(context, ByteArrayInputStream(encrypted.toByteArray()), "wrong-password")
            }.exceptionOrNull() is NexoBackupException,
        )

        val plain = ByteArrayOutputStream()
        SwitchPhoneBackupExporter.export(
            context, plain, selectedModules = setOf(BackupModuleId.WORKSPACE_FILES), password = null,
        )
        val plainBytes = plain.toByteArray()

        // Tampered file content (SHA-256 mismatch) rejected
        val tampered = rewriteZip(plainBytes) { name, data ->
            if (name.endsWith("safe.txt")) name to "tampered-bytes".toByteArray() else name to data
        }
        assertTrue(runCatching { NexoFullBackupArchive.import(context, tampered.inputStream()) }.exceptionOrNull() is NexoBackupException)

        // Path traversal rejected
        val traversal = addZipEntry(plainBytes, "../escape.txt", "evil".toByteArray())
        assertTrue(runCatching { NexoFullBackupArchive.import(context, traversal.inputStream()) }.exceptionOrNull() is NexoBackupException)

        // Raw .db injection rejected
        val rawDb = addZipEntry(plainBytes, "resources/workspace_files/rogue.db", "SQLite format 3".toByteArray())
        assertTrue(runCatching { NexoFullBackupArchive.import(context, rawDb.inputStream()) }.exceptionOrNull() is NexoBackupException)

        // Future database version rejected
        val futureDb = rewriteZip(plainBytes) { name, data ->
            if (name == SWITCH_MANIFEST_ENTRY) {
                val manifest = NexoBackupJsonStreams.json.decodeFromString<SwitchPhoneBackupManifest>(data.toString(Charsets.UTF_8))
                val bumped = manifest.copy(databaseVersions = manifest.databaseVersions + (DatabaseRegistry.CORE_DB_NAME to 99))
                name to NexoBackupJsonStreams.json.encodeToString(bumped).toByteArray(Charsets.UTF_8)
            } else name to data
        }
        assertTrue(runCatching { NexoFullBackupArchive.inspect(context, futureDb.inputStream()) }.exceptionOrNull() is NexoBackupException)
        assertFalse(NexoFullBackupArchive.hasPendingRestore(context))

        // Interrupted apply rolls back live workspace cleanly
        workspaceFile.writeText("live-before-crash")
        val control = NexoRestoreLock.controlDir(context).apply { mkdirs() }
        val rollbackCopy = File(control, "rollback/files/${SwitchPhoneModuleLayout.workspaceRelativePath(context.filesDir)}/safe.txt").apply {
            parentFile!!.mkdirs(); writeText("pre-crash-original")
        }
        workspaceFile.writeText("half-applied-garbage")
        val journal = SwitchPhoneRollbackFiles.RollbackJournal(
            touchedDatabases = emptyList(),
            originalDatabases = emptyList(),
            resourceUnits = listOf(SwitchPhoneModuleLayout.workspaceRelativePath(context.filesDir)),
            originalResourceUnits = listOf(SwitchPhoneModuleLayout.workspaceRelativePath(context.filesDir)),
        )
        NexoRestoreLock.writeControl(
            File(control, SwitchPhoneRollbackFiles.ROLLBACK_JOURNAL_NAME),
            NexoBackupJsonStreams.json.encodeToString(journal),
        )
        NexoRestoreLock.writeState(context, NexoRestoreLock.STATE_APPLYING)
        assertFalse(NexoFullBackupArchive.applyPendingRestore(context))
        assertEquals("pre-crash-original", workspaceFile.readText())
        assertFalse(rollbackCopy.exists())
        assertFalse(NexoFullBackupArchive.hasPendingRestore(context))
    }

    @Test
    fun failedReplacementImportPreservesPreviousDeferredRetry() = runBlocking {
        val previousSecrets = NexoRestoreLock.stagedSecretsFile(context)
        previousSecrets.parentFile!!.mkdirs()
        previousSecrets.writeText("previous retry")
        val previousSettings = NexoRestoreLock.pendingSettingsFile(context)
        NexoRestoreLock.writeControl(previousSettings, "previous settings")
        File(TerminalPrivateStorage.workspace(context.filesDir), "file.txt").apply {
            parentFile!!.mkdirs()
            writeText("workspace")
        }
        val archive = ByteArrayOutputStream()
        SwitchPhoneBackupExporter.export(context, archive, selectedModules = setOf(BackupModuleId.WORKSPACE_FILES))
        assertTrue(NexoFullBackupArchive.import(context, archive.toByteArray().inputStream()).restartRequired)
        File(NexoRestoreLock.stagedDir(context), SWITCH_MANIFEST_ENTRY).writeText("invalid")
        assertFalse(NexoFullBackupArchive.applyPendingRestore(context))
        assertEquals("previous retry", previousSecrets.readText())
        assertEquals("previous settings", NexoRestoreLock.readControl(previousSettings))
    }

    @Test
    fun interruptedRestoreCannotApplyDeferredSecretsToThePreviousDatabase() = runBlocking {
        val secrets = NexoRestoreLock.stagedSecretsFile(context)
        secrets.parentFile!!.mkdirs()
        val staged = NexoRestoreLock.stagedDir(context)
        staged.mkdirs()
        secrets.writeText("must remain unread")
        val wrapper = RestoreSecretsKeystoreWrapper { error("uncommitted secrets must not be opened") }
        for (state in listOf(null, NexoRestoreLock.STATE_PENDING, NexoRestoreLock.STATE_APPLYING)) {
            if (state != null) {
                staged.delete()
                NexoRestoreLock.writeState(context, state)
            }
            NexoFullBackupArchive.restorePortableSecretsAfterStartup(context, secretsWrapper = wrapper)
            assertEquals("must remain unread", secrets.readText())
        }
        assertFalse(NexoFullBackupArchive.applyPendingRestore(context))
        assertEquals(NexoRestoreLock.STATE_APPLYING, NexoRestoreLock.readState(context))
        assertEquals("must remain unread", secrets.readText())
    }

    @Test
    fun incompleteRollbackSnapshotNeverDeletesTheLiveDatabase() {
        val control = NexoRestoreLock.controlDir(context)
        val dbName = DatabaseRegistry.A2A_DB_NAME
        val db = context.getDatabasePath(dbName)
        db.parentFile!!.mkdirs()
        db.writeText("live")
        val journal = SwitchPhoneRollbackFiles.RollbackJournal(
            touchedDatabases = listOf(dbName), originalDatabases = listOf(dbName),
            resourceUnits = emptyList(), originalResourceUnits = emptyList(),
        )
        NexoRestoreLock.writeControl(
            File(control, SwitchPhoneRollbackFiles.ROLLBACK_JOURNAL_NAME),
            NexoBackupJsonStreams.json.encodeToString(journal),
        )
        NexoRestoreLock.writeState(context, NexoRestoreLock.STATE_APPLYING)
        assertFalse(NexoFullBackupArchive.applyPendingRestore(context))
        assertEquals("live", db.readText())
        assertEquals(NexoRestoreLock.STATE_APPLYING, NexoRestoreLock.readState(context))
    }

    @Test
    fun killableRestoreProcessSetIncludesPlugin2SandboxAndProtectsSystemBoundProcesses() {
        val killable = ProcessOwnership.killableSiblingSuffixesForRestore()
        assertTrue(":plugin2_sandbox" in killable)
        assertTrue(":a2a" in killable)
        assertFalse(":accessibility" in killable)
        assertFalse(":voice" in killable)
        assertFalse(":recognition" in killable)
        assertFalse(":restore" in killable)
    }

    @Test
    fun errorMidCaptureRollbackSnapshotPreservesAllLiveFilesAcrossRestart() = runBlocking {
        val workspaceFile = File(TerminalPrivateStorage.workspace(context.filesDir), "important.txt").apply {
            parentFile!!.mkdirs(); writeText("ARCHIVED_WORKSPACE")
        }
        val skillFile = File(context.filesDir, "skills/demo/SKILL.md").apply {
            parentFile!!.mkdirs(); writeText("ARCHIVED_SKILL")
        }
        val memoryFile = File(context.filesDir, "memory/core.md").apply {
            parentFile!!.mkdirs(); writeText("ARCHIVED_MEMORY")
        }

        val selected = setOf(
            BackupModuleId.MEMORY_AND_PERSONA,
            BackupModuleId.SKILLS_AND_MCP,
            BackupModuleId.WORKSPACE_FILES,
        )
        val archive = ByteArrayOutputStream()
        SwitchPhoneBackupExporter.export(context, archive, selectedModules = selected, password = null)

        // Mutate live files so we can verify every single unit stays intact after mid-snapshot error + restart
        workspaceFile.writeText("LIVE_WORKSPACE_INTACT")
        skillFile.writeText("LIVE_SKILL_INTACT")
        memoryFile.writeText("LIVE_MEMORY_INTACT")

        assertTrue(NexoFullBackupArchive.import(context, ByteArrayInputStream(archive.toByteArray())).restartRequired)
        DatabaseRegistry.closeAllForTests(context)

        var seenUnits = 0
        SwitchPhoneRestoreRollback.beforeSnapshotUnitCopy = { _ ->
            seenUnits++
            if (seenUnits == 2) throw IOException("simulated EACCES mid-captureRollbackSnapshot")
        }
        val failure = runCatching { NexoFullBackupArchive.applyPendingRestore(context) }.exceptionOrNull()
        SwitchPhoneRestoreRollback.beforeSnapshotUnitCopy = null

        assertTrue("Expected simulated IOException during snapshot capture", failure is IOException)
        assertEquals("LIVE_MEMORY_INTACT", memoryFile.readText())
        assertEquals("LIVE_SKILL_INTACT", skillFile.readText())
        assertEquals("LIVE_WORKSPACE_INTACT", workspaceFile.readText())

        // Simulate next app startup: all live files MUST remain 100% intact
        assertFalse(NexoFullBackupArchive.applyPendingRestore(context))
        assertEquals("LIVE_MEMORY_INTACT", memoryFile.readText())
        assertEquals("LIVE_SKILL_INTACT", skillFile.readText())
        assertEquals("LIVE_WORKSPACE_INTACT", workspaceFile.readText())
        assertFalse(NexoFullBackupArchive.hasPendingRestore(context))

        // Unfinished rollback journal left under STATE_PENDING must recover instead of deleting rollback
        val control = NexoRestoreLock.controlDir(context).apply { mkdirs() }
        val workspaceRel = SwitchPhoneModuleLayout.workspaceRelativePath(context.filesDir)
        File(control, "rollback/files/$workspaceRel/important.txt").apply {
            parentFile!!.mkdirs(); writeText("RECOVERED_FROM_PENDING_JOURNAL")
        }
        workspaceFile.delete()
        assertFalse(workspaceFile.exists())
        val pendingJournal = SwitchPhoneRollbackFiles.RollbackJournal(
            touchedDatabases = emptyList(),
            originalDatabases = emptyList(),
            resourceUnits = listOf(workspaceRel),
            originalResourceUnits = listOf(workspaceRel),
        )
        NexoRestoreLock.writeControl(
            File(control, SwitchPhoneRollbackFiles.ROLLBACK_JOURNAL_NAME),
            NexoBackupJsonStreams.json.encodeToString(pendingJournal),
        )
        NexoRestoreLock.writeState(context, NexoRestoreLock.STATE_PENDING)

        assertFalse(NexoFullBackupArchive.applyPendingRestore(context))
        assertTrue("Pending rollback journal must restore missing live files", workspaceFile.isFile)
        assertEquals("RECOVERED_FROM_PENDING_JOURNAL", workspaceFile.readText())
    }

    @Test
    fun savedConnectorsMailCloudDriveAndMcpOAuthSecretsRoundTripAcrossKeystores() = runBlocking {
        val oauthDir = File(context.noBackupFilesDir, SwitchPhoneModuleLayout.MCP_OAUTH_DIR_NAME)
        val sourceKey1 = SecretKeySpec(ByteArray(32) { (it + 11).toByte() }, "AES")
        val sourceKey2 = SecretKeySpec(ByteArray(32) { (it + 12).toByte() }, "AES")
        val sourceKey3 = SecretKeySpec(ByteArray(32) { (it + 13).toByte() }, "AES")
        val sourceKey4 = SecretKeySpec(ByteArray(32) { (it + 14).toByte() }, "AES")
        val destKey1 = SecretKeySpec(ByteArray(32) { (it + 21).toByte() }, "AES")
        val destKey2 = SecretKeySpec(ByteArray(32) { (it + 22).toByte() }, "AES")
        val destKey3 = SecretKeySpec(ByteArray(32) { (it + 23).toByte() }, "AES")
        val destKey4 = SecretKeySpec(ByteArray(32) { (it + 24).toByte() }, "AES")

        val sourceStores = BackupSecretStores(
            providerKeyCipher = ProviderApiKeyCipher { sourceKey1 },
            mcpSecretStore = McpSecretStore(context) { sourceKey2 },
            mcpOAuthStore = McpOAuthCredentialStore(oauthDir) { sourceKey3 },
            a2aSecretStore = A2ASecretStore(context) { sourceKey4 },
            plugin2SecretStore = pluginStore(),
        )
        val destStores = BackupSecretStores(
            providerKeyCipher = ProviderApiKeyCipher { destKey1 },
            mcpSecretStore = McpSecretStore(context) { destKey2 },
            mcpOAuthStore = McpOAuthCredentialStore(oauthDir) { destKey3 },
            a2aSecretStore = A2ASecretStore(context) { destKey4 },
            plugin2SecretStore = pluginStore(destination = true),
        )

        val connectorSecret = "SAVED_CONNECTOR_TOKEN_P016"
        val mailSecret = "MAIL_AUTH_CODE_P016"
        val drive115Access = "DRIVE_115_ACCESS_P016"
        val drive115Refresh = "DRIVE_115_REFRESH_P016"
        val drive123Access = "DRIVE_123_ACCESS_P016"
        val oauthAccess = "MCP_OAUTH_ACCESS_P016"
        val oauthRefresh = "MCP_OAUTH_REFRESH_P016"
        val mcpHeaderSecret = "MCP_HEADER_SECRET_P016"

        // 1. Saved Connector
        val sourceConnectorStore = sourceStores.connectorConfigStore(context)
        sourceConnectorStore.save(
            SavedConnectorConfig("conn-p016", "Saved REST", "rest", "https://api.example.com"),
            connectorSecret,
        )

        // 2. Built-in Mail
        val qqMail = requireNotNull(MailDirectory.find("qq_mail"))
        MailConnection(sourceStores.a2aSecretStore).save(qqMail, "alice@qq.com", MailLogin.CODE, mailSecret)

        // 3. Built-in CloudDrive 115 & 123
        val sourceCustodian = UnifiedSecretCustodian(
            context = context,
            mcpSecrets = sourceStores.mcpSecretStore,
            mcpOAuthSecrets = sourceStores.mcpOAuthStore,
            a2aSecrets = sourceStores.a2aSecretStore,
            connectorConfigs = sourceConnectorStore,
        )
        CloudDriveCapabilityBusAdapter.persist115Authorization(
            sourceCustodian,
            CloudDrive115.Authorization(
                CloudDriveToken(CloudDriveProvider.DRIVE_115, drive115Access, Instant.ofEpochMilli(1_900_000_000_000L)),
                drive115Refresh,
            ),
        )
        sourceCustodian.writeSecret(
            UnifiedSecretCustodian.cloudAlias(CloudDriveProvider.DRIVE_123),
            JSONObject().put("token", drive123Access).put("expires", 1_900_000_000_000L).toString(),
        )

        // 4. MCP OAuth + MCP Protected Headers
        val oauthResource = "https://mcp.example.com/rpc"
        val oauthCreatedAt = 123_456L
        val oauthBinding = McpOAuthBinding(
            resource = oauthResource,
            issuer = "https://auth.example.com",
            clientId = "nexo-client",
            redirectUri = NEXO_MCP_OAUTH_REDIRECT_URI,
            tokenEndpoint = mcpOAuthHttpsUrl("https://auth.example.com/token"),
        )
        val oauthProvider = McpOAuthProvider(
            binding = oauthBinding,
            authorizationEndpoint = mcpOAuthHttpsUrl("https://auth.example.com/authorize"),
            defaultScopes = listOf("tools:read"),
            requiresIssuerInCallback = false,
        )
        val oauthServer = McpServerSetting(
            id = "mcp-oauth-p016",
            name = "OAuth MCP",
            url = oauthResource,
            authorizationType = McpAuthorizationType.OAUTH,
            createdAt = oauthCreatedAt,
        )
        val headerServer = McpServerSetting(
            id = "mcp-header-p016",
            name = "Header MCP",
            url = "https://hdr.example.com/mcp",
            authorizationType = McpAuthorizationType.HEADERS,
            createdAt = 123_457L,
        )
        NexoCoreDatabase.get(context).mcpServerDao().insert(oauthServer.toEntity())
        NexoCoreDatabase.get(context).mcpServerDao().insert(headerServer.toEntity())
        sourceStores.mcpSecretStore.setOAuthBinding(
            oauthServer.id,
            oauthCreatedAt,
            oauthResource,
            JSONObject()
                .put("issuer", oauthBinding.issuer)
                .put("clientId", oauthBinding.clientId)
                .put("redirectUri", oauthBinding.redirectUri)
                .put("authorizationEndpoint", oauthProvider.authorizationEndpoint.toString())
                .put("tokenEndpoint", oauthBinding.tokenEndpoint.toString())
                .toString(),
        )
        sourceStores.mcpOAuthStore.save(
            oauthServer.id,
            oauthProvider,
            oauthCredential(oauthBinding, oauthAccess, oauthRefresh, 1_900_000_000_000L, listOf("tools:read")),
        )
        sourceStores.mcpSecretStore.setProtectedCredential(
            headerServer.id,
            "https://hdr.example.com/mcp",
            McpCredential.Headers(mapOf("X-Api-Key" to mcpHeaderSecret)),
        )

        // Scanner must detect secrets and plaintext export must be rejected
        val scan = SwitchPhoneBackupScanner.scan(context)
        assertTrue(scan.module(BackupModuleId.SKILLS_AND_MCP)!!.hasSecrets)
        assertTrue(SwitchPhoneBackupScanner.requiresPasswordForSelection(context, setOf(BackupModuleId.SKILLS_AND_MCP)))
        val denied = runCatching {
            SwitchPhoneBackupExporter.export(
                context,
                ByteArrayOutputStream(),
                selectedModules = setOf(BackupModuleId.SKILLS_AND_MCP),
                password = null,
                secretStores = sourceStores,
            )
        }.exceptionOrNull()
        assertTrue(denied is NexoBackupException)

        // Export encrypted archive
        val archive = ByteArrayOutputStream()
        SwitchPhoneBackupExporter.export(
            context = context,
            output = archive,
            selectedModules = setOf(BackupModuleId.SKILLS_AND_MCP),
            password = "p016-switch-password",
            secretStores = sourceStores,
        )
        val rawArchive = String(archive.toByteArray(), Charsets.ISO_8859_1)
        val allSecrets = listOf(
            connectorSecret, mailSecret, drive115Access, drive115Refresh,
            drive123Access, oauthAccess, oauthRefresh, mcpHeaderSecret,
        )
        allSecrets.forEach { secret ->
            assertFalse("Plaintext secret leaked in archive", rawArchive.contains(secret))
        }
        assertNoPlaintextSecretOnDisk(*allSecrets.toTypedArray())

        // Simulate fresh destination device: wipe all connector/mail/drive/mcp stores and DB rows
        listOf(
            SwitchPhoneModuleLayout.CONNECTOR_CONFIGS_PREFS_NAME,
            SwitchPhoneModuleLayout.A2A_SECRETS_PREFS_NAME,
            McpSecretStore.PREFERENCES_NAME,
            McpSecretStore.PROTECTED_PREFERENCES_NAME,
        ).forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        oauthDir.deleteRecursively()
        NexoCoreDatabase.get(context).mcpServerDao().delete(oauthServer.id)
        NexoCoreDatabase.get(context).mcpServerDao().delete(headerServer.id)

        // Stage, apply, and restore portable secrets onto destination Keystore (calling startup restore twice for idempotency)
        assertTrue(
            NexoFullBackupArchive.import(
                context = context,
                input = ByteArrayInputStream(archive.toByteArray()),
                password = "p016-switch-password",
                secretStores = destStores,
                secretsWrapper = RestoreSecretsKeystoreWrapper { stagingKey },
            ).restartRequired,
        )
        DatabaseRegistry.closeAllForTests(context)
        assertTrue(NexoFullBackupArchive.applyPendingRestore(context))
        NexoFullBackupArchive.restorePortableSecretsAfterStartup(context, secretsWrapper = RestoreSecretsKeystoreWrapper { stagingKey }, secretStores = destStores)
        NexoFullBackupArchive.restorePortableSecretsAfterStartup(context, secretsWrapper = RestoreSecretsKeystoreWrapper { stagingKey }, secretStores = destStores)

        // Verify Saved Connector round-tripped with destination Keystore
        val destConnectorStore = destStores.connectorConfigStore(context)
        val restoredConnector = destConnectorStore.load().single()
        assertEquals("conn-p016", restoredConnector.id)
        assertEquals(connectorSecret, destConnectorStore.tokenOrThrow(restoredConnector))
        assertTrue(runCatching { sourceConnectorStore.tokenOrThrow(restoredConnector) }.isFailure)

        // Verify Built-in Mail round-tripped
        val restoredMailAccount = MailConnection(destStores.a2aSecretStore).account(qqMail)
        assertNotNull(restoredMailAccount)
        assertEquals("alice@qq.com", restoredMailAccount!!.email)
        val restoredMailRaw = requireNotNull(ConnectorCredentialAliases.mail(qqMail).load(destStores.a2aSecretStore))
        assertEquals(mailSecret, JSONObject(restoredMailRaw).getString("credential"))

        // Verify Built-in CloudDrive 115 & 123 round-tripped
        val destCustodian = UnifiedSecretCustodian(
            context = context,
            mcpSecrets = destStores.mcpSecretStore,
            mcpOAuthSecrets = destStores.mcpOAuthStore,
            a2aSecrets = destStores.a2aSecretStore,
            connectorConfigs = destConnectorStore,
        )
        val restored115 = requireNotNull(
            CloudDriveCapabilityBusAdapter.readGrant(destCustodian, CloudDriveProvider.DRIVE_115),
        )
        assertEquals(drive115Access, restored115.token.accessToken)
        assertEquals(drive115Refresh, restored115.refreshToken)
        val restored123 = requireNotNull(
            CloudDriveCapabilityBusAdapter.readGrant(destCustodian, CloudDriveProvider.DRIVE_123),
        )
        assertEquals(drive123Access, restored123.token.accessToken)

        // Verify MCP OAuth round-tripped with destination Keystore
        assertNotNull(destStores.mcpSecretStore.oauthBinding(oauthServer.id, oauthCreatedAt, oauthResource))
        val restoredOAuth = requireNotNull(destStores.mcpOAuthStore.load(oauthServer.id, oauthProvider))
        assertEquals(oauthAccess, restoredOAuth.accessToken)
        assertEquals(oauthRefresh, restoredOAuth.refreshToken)
        assertEquals(listOf("tools:read"), restoredOAuth.scopes)
        assertTrue(runCatching { sourceStores.mcpOAuthStore.load(oauthServer.id, oauthProvider) }.isFailure)

        // Verify MCP Protected Headers round-tripped
        val restoredHeader = destStores.mcpSecretStore.protectedCredential(
            headerServer.id,
            McpAuthorizationType.HEADERS,
            "https://hdr.example.com/mcp",
        ) as McpCredential.Headers
        assertEquals(mcpHeaderSecret, restoredHeader.headers["X-Api-Key"])
    }

    @Test
    fun restoringTasksAndAutomationClearsLeasesAndResetsRunningRows() = runBlocking {
        val autoDb = NexoAutomationDatabase.get(context)
        val jobDao = autoDb.jobKernelDao()
        val taskDao = autoDb.agentTaskDao()

        jobDao.insertRecordIgnore(
            JobRecordEntity(
                id = "job-running",
                domain = "scheduled_task",
                subjectId = "def-1",
                state = "running",
                ownerId = "old-device-owner",
                createdAt = 100L,
                startedAt = 101L,
                updatedAt = 102L,
            ),
        )
        jobDao.insertRecordIgnore(
            JobRecordEntity(
                id = "job-leased",
                domain = "meeting_turn",
                subjectId = "room-1",
                state = "leased",
                ownerId = "old-device-owner",
                createdAt = 100L,
                updatedAt = 102L,
            ),
        )
        jobDao.insertRecordIgnore(
            JobRecordEntity(
                id = "job-succeeded",
                domain = "scheduled_task",
                subjectId = "def-1",
                state = "succeeded",
                createdAt = 100L,
                finishedAt = 200L,
                updatedAt = 200L,
            ),
        )
        jobDao.upsertLease(
            JobLeaseEntity(
                jobId = "job-running",
                ownerId = "old-device-owner",
                acquiredAt = 100L,
                heartbeatAt = 102L,
                expiresAt = 9_999_999_999_999L,
            ),
        )
        taskDao.insertDefinition(
            AgentTaskDefinitionEntity(
                id = "def-1",
                title = "Daily Check",
                runKind = AgentTaskRunKind.CHAT,
                targetId = "conv-1",
                promptTemplate = "check status",
                createdAt = 50L,
                updatedAt = 50L,
            ),
        )
        taskDao.insertRunIfAbsent(
            AgentTaskRunEntity(
                id = "run-running",
                definitionId = "def-1",
                scheduleId = null,
                scheduledFor = 100L,
                attempt = 1,
                idempotencyKey = "idem-running",
                state = AgentTaskState.RUNNING,
                localRunId = "old-runtime-id",
                createdAt = 100L,
                startedAt = 101L,
                updatedAt = 102L,
            ),
        )
        taskDao.insertRunIfAbsent(
            AgentTaskRunEntity(
                id = "run-leased",
                definitionId = "def-1",
                scheduleId = null,
                scheduledFor = 100L,
                attempt = 1,
                idempotencyKey = "idem-leased",
                state = AgentTaskState.LEASED,
                createdAt = 100L,
                updatedAt = 102L,
            ),
        )
        taskDao.insertLease(
            AgentTaskLeaseEntity(
                runId = "run-running",
                owner = "old-device-owner",
                expiresAt = 9_999_999_999_999L,
                heartbeatAt = 102L,
            ),
        )

        val archive = ByteArrayOutputStream()
        SwitchPhoneBackupExporter.export(
            context = context,
            output = archive,
            selectedModules = setOf(BackupModuleId.TASKS_AND_AUTOMATION),
            password = null,
        )

        assertTrue(NexoFullBackupArchive.import(context, ByteArrayInputStream(archive.toByteArray())).restartRequired)
        DatabaseRegistry.closeAllForTests(context)
        assertTrue(NexoFullBackupArchive.applyPendingRestore(context))

        val restoredAuto = NexoAutomationDatabase.get(context)
        val restoredJobDao = restoredAuto.jobKernelDao()
        val restoredTaskDao = restoredAuto.agentTaskDao()

        assertNull("job_leases must be empty after restore", restoredJobDao.lease("job-running"))
        val restoredRunningJob = requireNotNull(restoredJobDao.record("job-running"))
        assertEquals("interrupted", restoredRunningJob.state)
        assertNull(restoredRunningJob.ownerId)
        assertEquals("RESTORE_INTERRUPTED", restoredRunningJob.errorCode)
        assertNotNull(restoredRunningJob.finishedAt)

        val restoredLeasedJob = requireNotNull(restoredJobDao.record("job-leased"))
        assertEquals("interrupted", restoredLeasedJob.state)
        assertNull(restoredLeasedJob.ownerId)

        assertEquals("succeeded", restoredJobDao.record("job-succeeded")?.state)

        assertNull("agent_task_leases must be empty after restore", restoredTaskDao.lease("run-running"))
        val restoredRunningTask = requireNotNull(restoredTaskDao.run("run-running"))
        assertEquals(AgentTaskState.FAILED, restoredRunningTask.state)
        assertEquals("RESTORE_INTERRUPTED", restoredRunningTask.errorCode)
        assertNull(restoredRunningTask.localRunId)
        assertEquals(AgentTaskState.FAILED, restoredTaskDao.run("run-leased")?.state)
        assertEquals(0, restoredTaskDao.executingCount())
    }

    @Test
    fun fullBackupRestoresSearchableLibraryWithoutBrowserHistory() = runBlocking {
        libraryRoundTrip(password = null)
    }

    @Test
    fun encryptedBackupRestoresLibraryAndReplacesOnlySelectedData() = runBlocking {
        libraryRoundTrip(password = "test-passphrase")
    }

    private suspend fun libraryRoundTrip(password: String?) {
        val kb = KnowledgeBaseRepository
        val doc = kb.ingestMarkdown(context, "跨年报表", "# 报告\n\n源文件中的观测记录 zebra73", "file", tags = "归档")
        val table = kb.createTable(context, "跟进表", "销售", listOf("姓名", "状态"))
        val row = kb.upsertRow(context, table.id, mapOf("姓名" to "王晓", "状态" to "已核验"))
        val saved = BrowserBookmarksStore.addBookmark(context, "https://example.org/Case/A?q=M4#Part", "收藏路径")
        BrowserBookmarksStore.recordHistory(context, "https://source.invalid/private", "private-history")
        // A stale cache is not a source of truth. Restore must build both indices from source data.
        NexoCoreDatabase.get(context).knowledgeBaseDao().apply {
            deleteChunksForDocument(doc.id)
            upsertRow(row.copy(searchText = "stale"))
        }
        val out = ByteArrayOutputStream()
        val summary = NexoFullBackupArchive.export(context, out, password)
        assertEquals(BackupModuleId.ALL, summary.selectedModules)
        assertTrue(summary.moduleItemCounts.getValue(BackupModuleId.MEMORY_AND_PERSONA) >= 3)
        if (password == null) {
            ZipInputStream(out.toByteArray().inputStream()).use { zip ->
                while (zip.nextEntry != null) assertFalse(zip.readBytes().decodeToString().contains("private-history"))
            }
        }
        kb.deleteDocument(context, doc.id)
        kb.deleteTable(context, table.id)
        if (password != null) {
            kb.ingestMarkdown(context, "目标旧版", "临时修改", "file", existingId = doc.id)
        }
        BrowserBookmarksStore.removeBookmark(context, saved.bookmarks.first().url)
        BrowserBookmarksStore.clearHistory(context)
        val destination = BrowserBookmarksStore.recordHistory(context, "https://destination.invalid/local", "local history")
        assertTrue(NexoFullBackupArchive.import(context, out.toByteArray().inputStream(), password).restartRequired)
        DatabaseRegistry.closeAllForTests(context)
        assertTrue(NexoFullBackupArchive.applyPendingRestore(context))
        DatabaseRegistry.closeAllForTests(context)
        assertEquals(doc, kb.getDocument(context, doc.id))
        assertEquals(doc.id, kb.search(context, "跨年报表").first().documentId)
        assertEquals(doc.id, kb.search(context, "zebra73").first().documentId)
        val (restoredTable, restoredRows) = requireNotNull(kb.queryTable(context, table.id, "已核验"))
        assertEquals(table, restoredTable)
        assertEquals(row, restoredRows.single())
        val restored = BrowserBookmarksStore.load(context)
        assertEquals(saved.bookmarks, restored.bookmarks)
        assertEquals(destination.history, restored.history)
    }

    @Test
    fun legacyArchiveMissingLibraryPreservesDocumentsTablesAndBookmarks() = runBlocking {
        val archive = archiveWithoutLibrary(version = 1)
        val kb = KnowledgeBaseRepository
        val doc = kb.ingestMarkdown(context, "本机", "不能被旧版备份覆盖", "text")
        val table = kb.createTable(context, "已有表", "", listOf("阶段"))
        val row = kb.upsertRow(context, table.id, mapOf("阶段" to "处理中"))
        val saved = BrowserBookmarksStore.addBookmark(context, "https://local.invalid/Keep", "本机独有")
        assertTrue(NexoFullBackupArchive.import(context, archive.inputStream()).restartRequired)
        DatabaseRegistry.closeAllForTests(context)
        assertTrue(NexoFullBackupArchive.applyPendingRestore(context))
        assertEquals(doc, kb.getDocument(context, doc.id))
        assertEquals(doc.id, kb.search(context, "不能被旧版备份覆盖").first().documentId)
        assertEquals(row, requireNotNull(kb.queryTable(context, table.id)).second.single())
        assertEquals(saved, BrowserBookmarksStore.load(context))
    }

    @Test
    fun restoredNotebookRendersTablesAndExistingFilesInOneDirectory() {
        val target = File(context.cacheDir, "restored-notebook-test")
        target.deleteRecursively()
        try {
            val files = File(target, "legacy-files").apply { mkdirs() }
            File(files, "attachment.txt").writeText("attachment")
            val note = JSONObject().put("id", "note-1").put("title", "Title")
                .put("text", "Body [file](notepad:attachment.txt)").put("onDeviceOnly", 0)
            val records = JSONObject().put("notes", org.json.JSONArray().put(note))
            NotebookExport.exportRestored(context, records, target)
            val index = JSONObject(File(target, "index.json").readText())
            val entry = index.getJSONArray("notes").getJSONObject(0)
            assertFalse(entry.getBoolean("onDeviceOnly"))
            assertTrue(File(target, entry.getString("path")).readText().contains("../../legacy-files/attachment.txt"))
            assertEquals("attachment", File(files, "attachment.txt").readText())
            assertFalse(File(files, "legacy-files").exists())
        } finally {
            target.deleteRecursively()
        }
    }

    @Test
    fun interruptedLegacyNotebookRestoreRollsBackOnlyTheJournaledDirectory() {
        val unit = "workspace/notebook-export/" + "a".repeat(64)
        val target = File(context.filesDir, unit)
        val sibling = File(target.parentFile, "unrelated/note.md")
        sibling.parentFile!!.mkdirs()
        sibling.writeText("keep")
        try {
            val control = NexoRestoreLock.controlDir(context).apply { mkdirs() }
            val journal = SwitchPhoneRollbackFiles.capture(
                context, NexoRestoreLock.rollbackDir(context), emptyList(), emptyList(), listOf(unit),
            )
            NexoRestoreLock.writeControl(
                File(control, SwitchPhoneRollbackFiles.ROLLBACK_JOURNAL_NAME),
                NexoBackupJsonStreams.json.encodeToString(journal),
            )
            NexoRestoreLock.writeState(context, NexoRestoreLock.STATE_APPLYING)
            val note = JSONObject().put("id", "n").put("text", "partial")
            NotebookExport.exportRestored(context, JSONObject().put("notes", org.json.JSONArray().put(note)), target)
            assertTrue(File(target, "index.json").isFile)
            assertFalse(NexoFullBackupArchive.applyPendingRestore(context))
            assertFalse(target.exists())
            assertEquals("keep", sibling.readText())
        } finally {
            sibling.delete()
            target.deleteRecursively()
        }
    }

    @Test
    fun restoredNotebookRendersLegacyFilesWithoutTables() {
        val target = File(context.cacheDir, "restored-notebook-files-test")
        target.deleteRecursively()
        try {
            val files = File(target, "legacy-files").apply { mkdirs() }
            val entry = JSONObject().put("id", "legacy").put("title", "Old").put("text", "Content")
            File(files, "entries.json").writeText(JSONObject().put("version", 1)
                .put("entries", org.json.JSONArray().put(entry)).toString())
            NotebookExport.exportRestored(context, JSONObject(), target)
            val item = JSONObject(File(target, "index.json").readText()).getJSONArray("notes").getJSONObject(0)
            assertTrue(item.getBoolean("onDeviceOnly"))
            assertEquals("# Old\n\nContent\n", File(target, item.getString("path")).readText())
        } finally {
            target.deleteRecursively()
        }
    }

    @Test
    fun v2ArchiveMissingLibraryRejectedEvenWithValidChecksums() = runBlocking {
        val archive = archiveWithoutLibrary(version = 2)
        val doc = KnowledgeBaseRepository.ingestMarkdown(context, "本机", "保留原文", "text")
        val saved = BrowserBookmarksStore.addBookmark(context, "https://local.invalid/Keep", "本机")
        assertTrue(runCatching { NexoFullBackupArchive.import(context, archive.inputStream()) }.isFailure)
        assertFalse(NexoFullBackupArchive.hasPendingRestore(context))
        assertEquals(doc, KnowledgeBaseRepository.getDocument(context, doc.id))
        assertEquals(saved, BrowserBookmarksStore.load(context))
    }

    @Test
    fun unreadableDestinationHistoryRollsBackTheWholeLibraryRestore() = runBlocking {
        val kb = KnowledgeBaseRepository
        val source = kb.ingestMarkdown(context, "来源文档", "来源内容", "file")
        BrowserBookmarksStore.addBookmark(context, "https://example.org/source", "源收藏")
        val bytes = ByteArrayOutputStream()
        NexoFullBackupArchive.export(context, bytes,
            selectedModules = setOf(BackupModuleId.MEMORY_AND_PERSONA, BackupModuleId.APP_SETTINGS))
        val local = kb.ingestMarkdown(context, "本地修改", "目标资料", "file", existingId = source.id)
        val library = File(context.filesDir, SwitchPhoneBookmarks.RELATIVE_FILE)
        library.writeText("{truncated")
        assertTrue(NexoFullBackupArchive.import(context, bytes.toByteArray().inputStream()).restartRequired)
        DatabaseRegistry.closeAllForTests(context)
        assertTrue(runCatching { NexoFullBackupArchive.applyPendingRestore(context) }.isFailure)
        assertEquals("{truncated", library.readText())
        assertEquals(local, kb.getDocument(context, local.id))
        assertEquals(local.id, kb.search(context, "目标资料").first().documentId)
    }

    private suspend fun archiveWithoutLibrary(version: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        val modules = setOf(BackupModuleId.MEMORY_AND_PERSONA, BackupModuleId.APP_SETTINGS)
        NexoFullBackupArchive.export(context, bytes, selectedModules = modules)
        val changes = mutableMapOf<String, ByteArray>()
        val json = NexoBackupJsonStreams.json
        return rewriteZip(bytes.toByteArray()) { path, body ->
            when (path) {
                SWITCH_MANIFEST_ENTRY -> {
                    val manifest = json.decodeFromString<SwitchPhoneBackupManifest>(body.decodeToString())
                    val entries = manifest.entries.map { entry ->
                        changes[entry.path]?.let {
                            entry.copy(size = it.size.toLong(), sha256 = SwitchPhoneModuleLayout.archive.sha256Hex(it))
                        } ?: entry
                    }
                    val summaries = manifest.moduleSummaries.map { summary ->
                        val members = entries.filter { it.moduleId == summary.moduleId }
                        summary.copy(bytes = members.sumOf { it.size }, sha256 = SwitchPhoneModuleLayout.archive.moduleSha256(members))
                    }
                    path to json.encodeToString(manifest.copy(schemaVersion = version, entries = entries,
                        moduleSummaries = summaries, totalBytes = entries.sumOf { it.size })).toByteArray()
                }
                in modules.map(SwitchPhoneModuleLayout.archive::modulePayloadEntry) -> {
                    val payload = json.decodeFromString<SwitchPhoneModulePayload>(body.decodeToString())
                    val legacy = payload.copy(tables = payload.tables.filterNot { it.table.startsWith("kb_") })
                    val data = JSONObject(json.encodeToString(legacy)).apply { remove("browserBookmarks") }
                    path to data.toString().toByteArray().also { changes[path] = it }
                }
                else -> path to body
            }
        }
    }

    private fun assertNoPlaintextSecretOnDisk(vararg secrets: String) {
        val roots = listOf(context.cacheDir, context.noBackupFilesDir, NexoRestoreLock.controlDir(context))
        roots.filter { it.exists() }.forEach { root ->
            root.walkTopDown().filter { it.isFile }.forEach { file ->
                val raw = runCatching { file.readBytes().toString(Charsets.ISO_8859_1) }.getOrDefault("")
                secrets.forEach { secret ->
                    assertFalse("Plaintext secret leaked to disk at ${file.path}", raw.contains(secret))
                }
            }
        }
    }

    private fun rewriteZip(bytes: ByteArray, transform: (String, ByteArray) -> Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    val (newName, newBytes) = transform(e.name, zis.readBytes())
                    zos.putNextEntry(ZipEntry(newName))
                    zos.write(newBytes)
                    zos.closeEntry()
                    zis.closeEntry()
                }
            }
        }
        return out.toByteArray()
    }

    private fun addZipEntry(bytes: ByteArray, extraName: String, extraBytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    zos.putNextEntry(ZipEntry(e.name))
                    zos.write(zis.readBytes())
                    zos.closeEntry()
                    zis.closeEntry()
                }
            }
            zos.putNextEntry(ZipEntry(extraName))
            zos.write(extraBytes)
            zos.closeEntry()
        }
        return out.toByteArray()
    }
}
