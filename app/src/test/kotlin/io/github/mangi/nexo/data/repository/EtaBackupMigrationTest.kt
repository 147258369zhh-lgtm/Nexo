package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.db.ProviderEntity
import io.github.mangi.nexo.data.db.ProviderModelEntity
import io.github.mangi.nexo.data.db.ProviderWithModelsSeed
import io.github.mangi.nexo.data.model.ProviderAuthModes
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class EtaBackupMigrationTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun inspectsEtaGeneratedLogicalJsonAsMigratableLegacyData() = runBlocking {
        val eta = etaJson()
        val summary = EtaBackupMigration.inspect(context, ByteArrayInputStream(eta))
        assertTrue(summary.legacySource)
        assertEquals("Eta", summary.sourceVersionName)
        assertNull(summary.sourceApplicationId)
        assertEquals(8, summary.migrationSchemaVersion)
        assertEquals(0, summary.providerCount)
        assertEquals(0, summary.conversationCount)
    }

    @Test
    fun conversionRetainsEtaHttpProviderSupportAndLeavesHttpsDefaultsClosed() = runBlocking {
        val eta = """{"format":"eta-backup","schemaVersion":8,"exportedAt":1,"providers":[{"provider":{"id":"p-http","baseUrl":"http://example.test/v1"}},{"provider":{"id":"p-https","baseUrl":"https://example.test/v1"}}]}"""
            .toByteArray(Charsets.UTF_8)
        lateinit var converted: kotlinx.serialization.json.JsonObject
        EtaBackupReader.read(eta.inputStream(), null, NexoBackupDocument.FORMAT) {
            converted = kotlinx.serialization.json.Json.parseToJsonElement(it.readBytes().decodeToString()).jsonObject
            NexoBackupSummary(0, 0, 0, 0, 0)
        }
        assertEquals("nexo-backup", converted["format"]?.jsonPrimitive?.content)
        val providers = converted["providers"]!!.jsonArray
        assertEquals(true, providers[0].jsonObject["provider"]!!.jsonObject["allowInsecureHttp"]?.jsonPrimitive?.content?.toBoolean())
        assertTrue(providers[1].jsonObject["provider"]!!.jsonObject["allowInsecureHttp"] == null)
    }

    @Test
    fun decryptsEtaPasswordProtectedLogicalBackup() = runBlocking {
        val summary = EtaBackupMigration.inspect(context, ByteArrayInputStream(encryptEta(etaJson(), "test-pass")), "test-pass")
        assertTrue(summary.legacySource)
        assertTrue(summary.encrypted)
        assertEquals(8, summary.migrationSchemaVersion)
    }

    @Test
    fun inspectsEtaFullArchiveAfterManifestAndEntryHashValidation() = runBlocking {
        val etaJson = etaJson()
        val archive = fullArchive(etaJson)
        val summary = EtaBackupMigration.inspect(context, ByteArrayInputStream(archive))
        assertTrue(summary.legacySource)
        assertTrue(summary.fullArchive)
        assertEquals(8, summary.migrationSchemaVersion)
    }

    @Test
    fun rejectsEtaFullArchiveWithIncorrectLogicalEntryDigest() = runBlocking {
        val archive = fullArchive(etaJson(), corruptLogicalDigest = true)
        val failure = runCatching { EtaBackupMigration.inspect(context, ByteArrayInputStream(archive)) }.exceptionOrNull()
        assertTrue(failure is NexoBackupException)
        assertTrue(failure?.message.orEmpty().contains("校验失败"))
    }

    @Test
    fun etaImportMergesProvidersModelsConversationsAndMemoryWithoutOverwritingExistingData() = runBlocking {
        NexoDatabase.closeForTests()
        context.deleteDatabase("nexo.db")
        SettingsDataStore.init(context)
        AgentMemoryRepository.init(context)
        val cipher = testProviderApiKeyCipher()
        ProviderRepository.init(context, cipher)

        fun providerRow(
            id: String,
            name: String,
            baseUrl: String,
            apiKey: String = "",
            apiKeyCiphertext: String = "",
            sortOrder: Int = 0,
        ) = ProviderEntity(
            id = id,
            type = "openai-compatible",
            name = name,
            baseUrl = baseUrl,
            apiKeyCiphertext = apiKeyCiphertext,
            isEnabled = true,
            isBuiltIn = false,
            sortOrder = sortOrder,
            systemPrompt = null,
            customHeadersJson = "[]",
            customBodyJson = "[]",
            createdAt = 100L,
            endpointMode = "chat_completions",
            hostedWebSearchEnabled = false,
            anthropicVersion = "",
            authMode = ProviderAuthModes.API_KEY,
            allowInsecureHttp = false,
            apiKey = apiKey,
        )

        fun modelRow(id: String, providerId: String, modelId: String, displayName: String, sortOrder: Int = 0) =
            ProviderModelEntity(
                id = id,
                providerId = providerId,
                modelId = modelId,
                displayName = displayName,
                isEnabled = true,
                isBuiltIn = false,
                sortOrder = sortOrder,
                ownedBy = null,
                contextWindow = 128_000,
                contextWindowOverride = null,
                inputModalitiesJson = """["text"]""",
                outputModalitiesJson = """["text"]""",
                attachment = false,
                toolCall = true,
                reasoning = false,
                reasoningOverride = null,
                structuredOutput = true,
                supportsTemperature = true,
                customHeadersJson = "[]",
                customBodyJson = "[]",
                source = "manual",
                createdAt = 100L,
            )

        val db = NexoDatabase.get(context)
        val existingProvider = providerRow(
            id = "p-shared",
            name = "Nexo Existing Provider",
            baseUrl = "https://nexo.example/v1",
            apiKeyCiphertext = "enc-existing-key",
            sortOrder = 0,
        )
        val existingModel = modelRow("m-existing-1", "p-shared", "gpt-5", "GPT-5 Nexo", 0)
        val nexoOnlyProvider = providerRow("p-nexo-only", "Nexo Private Relay", "https://private.nexo/v1", sortOrder = 1)
        val nexoOnlyModel = modelRow("m-nexo-only", "p-nexo-only", "deepseek-v3", "DeepSeek V3", 0)
        db.providerDao().replaceAll(
            listOf(
                ProviderWithModelsSeed(existingProvider, listOf(existingModel)),
                ProviderWithModelsSeed(nexoOnlyProvider, listOf(nexoOnlyModel)),
            ),
        )
        db.conversationDao().replaceAll(
            conversations = listOf(
                ConversationEntity(id = "conv-nexo", title = "Nexo 现有对话", thinkingEnabled = false, createdAt = 100L, updatedAt = 200L),
                ConversationEntity(id = "conv-same", title = "Nexo 已修改标题", thinkingEnabled = false, createdAt = 100L, updatedAt = 300L),
            ),
            messages = listOf(
                ConversationMessageEntity(id = "msg-nexo-1", conversationId = "conv-nexo", sortIndex = 0, type = "user", content = "Nexo 消息"),
                ConversationMessageEntity(id = "msg-same-1", conversationId = "conv-same", sortIndex = 0, type = "user", content = "Nexo 保留内容"),
            ),
            state = null,
        )
        AgentMemoryRepository.replaceAll("Nexo 原有记忆")

        val etaDoc = NexoBackupDocument(
            format = "eta-backup",
            schemaVersion = 8,
            exportedAt = 1_765_000_000_000L,
            providers = listOf(
                NexoBackupProvider(
                    provider = providerRow(
                        id = "p-shared",
                        name = "Eta Old Name",
                        baseUrl = "https://eta.old/v1",
                        apiKey = "eta-key-should-not-overwrite",
                        sortOrder = 0,
                    ),
                    models = listOf(
                        modelRow("m-existing-1", "p-shared", "gpt-5", "GPT-5 Eta", 0),
                        modelRow("m-eta-added", "p-shared", "gpt-4o", "GPT-4o Eta", 1),
                    ),
                ),
                NexoBackupProvider(
                    provider = providerRow(
                        id = "p-eta-http",
                        name = "Eta LAN Relay",
                        baseUrl = "http://192.168.1.9:8080/v1",
                        sortOrder = 1,
                    ),
                    models = listOf(
                        modelRow("m-eta-lan", "p-eta-http", "qwen-max", "Qwen Max", 0),
                    ),
                ),
            ),
            conversations = listOf(
                ConversationEntity(id = "conv-same", title = "Eta 旧标题不应覆盖", thinkingEnabled = false, createdAt = 50L, updatedAt = 60L),
                ConversationEntity(id = "conv-eta-new", title = "Eta 历史对话", thinkingEnabled = false, createdAt = 80L, updatedAt = 90L),
            ),
            messages = listOf(
                ConversationMessageEntity(id = "msg-same-1", conversationId = "conv-same", sortIndex = 0, type = "user", content = "Eta 旧内容"),
                ConversationMessageEntity(id = "msg-eta-1", conversationId = "conv-eta-new", sortIndex = 0, type = "user", content = "来自 Eta 的对话内容"),
            ),
            memoryMd = "Eta 导入的新记忆",
            includedContents = setOf(NexoBackupContent.MODELS, NexoBackupContent.CHATS, NexoBackupContent.MEMORY),
        )
        val etaBytes = NexoBackupJsonStreams.json.encodeToString(etaDoc).toByteArray(Charsets.UTF_8)

        EtaBackupMigration.import(context, ByteArrayInputStream(etaBytes), forgetCredentials = {}, providerKeyCipher = cipher)

        val mergedProviders = db.providerDao().providers().associateBy { it.provider.id }
        assertTrue("Existing Nexo-only provider must remain", "p-nexo-only" in mergedProviders)
        assertTrue("New Eta provider must be added", "p-eta-http" in mergedProviders)
        assertTrue("Eta HTTP provider must enable allowInsecureHttp", mergedProviders["p-eta-http"]!!.provider.allowInsecureHttp)
        val shared = mergedProviders["p-shared"]!!
        assertEquals("Nexo Existing Provider", shared.provider.name)
        assertEquals("enc-existing-key", shared.provider.apiKeyCiphertext)
        assertEquals(setOf("gpt-5", "gpt-4o"), shared.models.map { it.modelId }.toSet())

        val mergedConversations = db.conversationDao().conversationEntities().associateBy { it.id }
        assertEquals(setOf("conv-nexo", "conv-same", "conv-eta-new"), mergedConversations.keys)
        assertEquals("Nexo 已修改标题", mergedConversations["conv-same"]!!.title)
        assertEquals("Eta 历史对话", mergedConversations["conv-eta-new"]!!.title)
        val mergedMessages = db.conversationDao().messages().groupBy { it.conversationId }
        assertEquals("Nexo 保留内容", mergedMessages["conv-same"]!!.single().content)
        assertEquals("来自 Eta 的对话内容", mergedMessages["conv-eta-new"]!!.single().content)

        val mergedMemory = AgentMemoryRepository.snapshot().content
        assertTrue("Existing memory preserved", mergedMemory.contains("Nexo 原有记忆"))
        assertTrue("Eta memory merged", mergedMemory.contains("Eta 导入的新记忆"))
        assertTrue(mergedMemory.contains("<!-- Nexo 导入记忆 -->"))
        assertTrue(!mergedMemory.contains("<!-- Eta 导入记忆 -->"))
    }

    private fun etaJson(): ByteArray = NexoBackupJsonStreams.json.encodeToString(
        NexoBackupDocument(
            format = "eta-backup",
            schemaVersion = 8,
            exportedAt = 1_765_000_000_000,
            includedContents = setOf(NexoBackupContent.MODELS),
        ),
    ).toByteArray(Charsets.UTF_8)

    private fun fullArchive(logical: ByteArray, corruptLogicalDigest: Boolean = false, encrypted: Boolean = false, rootDir: Boolean = false): ByteArray {
        val logicalHash = sha256(logical).let { if (corruptLogicalDigest) "0".repeat(64) else it }
        val sectionNames = listOf(
            "core", "runtime", "meeting", "meeting_artifacts", "conversation_extensions", "learning", "tasks",
            "a2a", "projects", "notifications", "mcp_skills", "settings", "secrets", "workspace",
        )
        val emptyHash = sha256(ByteArray(0))
        val sections = sectionNames.joinToString(",") { name ->
            val hasLogical = name == "core"
            """{"name":"$name","present":$hasLogical,"entryCount":${if (hasLogical) 1 else 0},"files":${if (hasLogical) 1 else 0},"bytes":${if (hasLogical) logical.size else 0},"sha256":"${if (hasLogical) sectionHash("eta-backup.json", logicalHash) else emptyHash}","recordCount":0}"""
        }
        val roots = listOf("databases", "shared_prefs", "files", "no_backup").joinToString(",") {
            """{"name":"$it","present":${it == "files" && rootDir}}"""
        }
        val directories = if (rootDir) """[{"path":"data/files"}]""" else "[]"
        val manifest = """{"format":"eta-full-backup","schemaVersion":3,"exportedAt":1765000000000,"appVersion":"Eta","encrypted":$encrypted,"roots":[$roots],"sections":[$sections],"entries":[{"path":"eta-backup.json","section":"core","size":${logical.size},"sha256":"$logicalHash","recordCount":0}],"links":[],"directories":$directories,"totalEntries":1,"totalBytes":${logical.size},"providerCount":0,"modelCount":0,"conversationCount":0,"messageCount":0}""".toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                if (rootDir) {
                    zip.putNextEntry(ZipEntry("data/files/"))
                    zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry("eta-backup.json")); zip.write(logical); zip.closeEntry()
                zip.putNextEntry(ZipEntry("manifest.json")); zip.write(manifest); zip.closeEntry()
            }
        }.toByteArray()
    }

    private fun sectionHash(path: String, hash: String): String = MessageDigest.getInstance("SHA-256").run {
        update(path.toByteArray(Charsets.UTF_8)); update(0); update(hash.toByteArray(Charsets.US_ASCII)); update('\n'.code.toByte())
        digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun encryptEta(plain: ByteArray, password: String): ByteArray {
        val salt = ByteArray(16) { it.toByte() }
        val noncePrefix = ByteArray(8) { (it + 3).toByte() }
        val iterations = 180_000
        val keySpec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(keySpec).encoded }
            finally { keySpec.clearPassword() }
        val output = ByteArrayOutputStream()
        output.write("ETABAK1\u0000".toByteArray(Charsets.US_ASCII))
        output.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(2).array())
        output.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(iterations).array())
        output.write(salt.size)
        output.write(salt)
        output.write(noncePrefix)
        fun writeFrame(index: Int, payload: ByteArray) {
            val iv = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).put(noncePrefix).putInt(index).array()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            val encrypted = cipher.doFinal(payload)
            output.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(encrypted.size).array())
            output.write(encrypted)
        }
        writeFrame(0, byteArrayOf(0) + plain)
        writeFrame(1, byteArrayOf(1))
        output.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(-1).array())
        key.fill(0)
        return output.toByteArray()
    }


    @Test
    fun readsRealRootsAndOneByteReadsAndValidatesTheWholeEncryptedZipBeforeImport() = runBlocking {
        val archive = fullArchive(etaJson(), encrypted = true, rootDir = true)
        val bytes = encryptEta(archive, "fixture")
        val slow = object : ByteArrayInputStream(bytes) {
            override fun read(buffer: ByteArray, offset: Int, length: Int) = super.read(buffer, offset, minOf(length, 1))
        }
        val summary = EtaBackupMigration.inspect(context, slow, "fixture")
        assertTrue(summary.fullArchive && summary.encrypted && summary.legacySource)
        var consumed = false
        val failure = runCatching {
            EtaBackupReader.read(bytes.copyOf(bytes.size - 4).inputStream(), "fixture", NexoBackupDocument.FORMAT) {
                consumed = true
                NexoBackupSummary(0, 0, 0, 0, 0)
            }
        }.exceptionOrNull()
        assertTrue(failure is NexoBackupException)
        assertTrue(!consumed)
    }
}
