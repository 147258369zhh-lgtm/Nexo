package io.github.mangi.nexo.data.db

import androidx.room.support.getSupportWrapper
import android.app.Application
import android.content.Context
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoCoreDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NexoDatabaseMigrationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @After
    fun tearDown() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun coreDatabaseStartsAtCleanV1WithEncryptedProviderAndPromptOptimizationColumns() = runBlocking(Dispatchers.IO) {
        val db = NexoCoreDatabase.get(context)
        assertEquals(NEXO_DATABASE_VERSION, db.getSupportWrapper().version)
        assertEquals(DatabaseRegistry.CORE_DB_VERSION, NEXO_DATABASE_VERSION)

        db.providerDao().upsertProvider(
            ProviderEntity(
                id = "p-1",
                type = "openai_compatible",
                name = "Fixture",
                baseUrl = "https://example.invalid/v1",
                apiKeyCiphertext = "enc:v1:ciphertext",
                isEnabled = true,
                isBuiltIn = false,
                sortOrder = 0,
                systemPrompt = null,
                customHeadersJson = "[]",
                customBodyJson = "[]",
                createdAt = 100L,
                endpointMode = "chat_completions",
                hostedWebSearchEnabled = false,
                anthropicVersion = "",
                authMode = ProviderAuthModes.API_KEY,
                allowInsecureHttp = true,
            ),
        )
        db.providerDao().upsertModels(
            listOf(
                ProviderModelEntity(
                    id = "p-1::m-1",
                    providerId = "p-1",
                    modelId = "m-1",
                    displayName = "Model 1",
                    isEnabled = true,
                    isBuiltIn = false,
                    sortOrder = 0,
                    ownedBy = null,
                    contextWindow = 128_000,
                    contextWindowOverride = null,
                    inputModalitiesJson = "[]",
                    outputModalitiesJson = "[]",
                    attachment = null,
                    toolCall = true,
                    tryUnknownCapabilities = false,
                    reasoning = null,
                    reasoningOverride = null,
                    structuredOutput = null,
                    supportsTemperature = null,
                    customHeadersJson = "[]",
                    customBodyJson = "[]",
                    source = ModelSource.MANUAL.name,
                    createdAt = 100L,
                ),
            ),
        )
        db.conversationDao().insertConversations(
            listOf(ConversationEntity(id = "c-1", title = "Core", thinkingEnabled = false, createdAt = 10L, updatedAt = 10L)),
        )
        db.conversationDao().insertMessages(
            listOf(ConversationMessageEntity(id = "m-1", conversationId = "c-1", sortIndex = 0, type = "user", content = "原始消息")),
        )

        DatabaseRegistry.closeAllForTests(context)
        val reopened = NexoDatabase.get(context)
        val provider = reopened.providerDao().providers().single()
        assertEquals("enc:v1:ciphertext", provider.provider.apiKeyCiphertext)
        assertTrue(provider.provider.allowInsecureHttp)
        assertEquals(1, provider.models.size)

        val message = reopened.conversationDao().messagesPage("c-1", 10, 0).single()
        assertEquals("原始消息", message.content)
        assertNull(message.promptOptimizedContent)
        assertFalse(message.promptOptimizationAttempted)
        assertNull(message.promptOptimizationPendingRunId)

        // Verify model_providers has no plaintext api_key column in clean v1 schema.
        val columns = reopened.getSupportWrapper().query("PRAGMA table_info(model_providers)").use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(1)) }
        }
        assertTrue("api_key_ciphertext" in columns)
        assertFalse("api_key" in columns)
        assertTrue("allow_insecure_http" in columns)
    }

    @Test
    fun migration2To3AddsNullableTelemetryColumnsWithoutDataLoss() = runBlocking(Dispatchers.IO) {
        val dbFile = context.getDatabasePath("test_core_v2_migration.db")
        dbFile.parentFile?.mkdirs()
        if (dbFile.exists()) dbFile.delete()
        val sqlite = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            sqlite.execSQL(
                "CREATE TABLE `conversation_messages` (" +
                    "`id` TEXT NOT NULL PRIMARY KEY, " +
                    "`conversation_id` TEXT NOT NULL, " +
                    "`sort_index` INTEGER NOT NULL, " +
                    "`type` TEXT NOT NULL, " +
                    "`content` TEXT NOT NULL, " +
                    "`images_json` TEXT NOT NULL, " +
                    "`is_edited` INTEGER NOT NULL DEFAULT 0, " +
                    "`render_markdown` INTEGER, " +
                    "`context_tokens` INTEGER, " +
                    "`input_tokens` INTEGER, " +
                    "`output_tokens` INTEGER, " +
                    "`reasoning_tokens` INTEGER, " +
                    "`cached_tokens` INTEGER, " +
                    "`elapsed_seconds` INTEGER, " +
                    "`tool_name` TEXT, " +
                    "`tool_status` TEXT, " +
                    "`arguments_summary` TEXT, " +
                    "`result_summary` TEXT, " +
                    "`image_count` INTEGER NOT NULL, " +
                    "`tools_json` TEXT NOT NULL, " +
                    "`content_parts_json` TEXT NOT NULL DEFAULT '[]', " +
                    "`prompt_optimized_content` TEXT, " +
                    "`prompt_optimization_attempted` INTEGER NOT NULL DEFAULT 0, " +
                    "`prompt_optimization_pending_run_id` TEXT)",
            )
            sqlite.execSQL(
                "INSERT INTO `conversation_messages` " +
                    "(`id`,`conversation_id`,`sort_index`,`type`,`content`,`images_json`,`image_count`,`tools_json`,`output_tokens`) " +
                    "VALUES ('msg-legacy','conv-1',0,'assistant','旧回复','[]',0,'[]',120)",
            )
            sqlite.version = 2
        } finally {
            sqlite.close()
        }

        val helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(3) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                        if (oldVersion == 2 && newVersion == 3) {
                            NexoCoreDatabase.MIGRATION_2_3.migrate(db)
                        }
                    }
                })
                .build(),
        )
        try {
            val migrated = helper.writableDatabase
            val cols = migrated.query("PRAGMA table_info(conversation_messages)").use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(1)) }
            }
            assertTrue("duration_ms" in cols)
            assertTrue("first_text_ms" in cols)
            assertTrue("model_name" in cols)

            migrated.query("SELECT id, content, output_tokens, duration_ms, first_text_ms, model_name FROM conversation_messages WHERE id = 'msg-legacy'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("msg-legacy", c.getString(0))
                assertEquals("旧回复", c.getString(1))
                assertEquals(120, c.getInt(2))
                assertTrue(c.isNull(3))
                assertTrue(c.isNull(4))
                assertTrue(c.isNull(5))
            }
        } finally {
            helper.close()
            dbFile.delete()
        }
    }

    @Test
    fun migration5To6AddsUpstreamRouteColumnsAndPersistsMultiAccountMetadata() = runBlocking(Dispatchers.IO) {
        val db = NexoCoreDatabase.get(context)
        db.providerDao().upsertProvider(
            ProviderEntity(
                id = "magpie-1",
                type = "openai_compatible",
                name = "Nexo Gateway",
                baseUrl = "http://127.0.0.1:4141/v1",
                apiKeyCiphertext = "enc:v1:k",
                isEnabled = true,
                isBuiltIn = false,
                sortOrder = 0,
                systemPrompt = null,
                customHeadersJson = "[]",
                customBodyJson = "[]",
                createdAt = 100L,
                endpointMode = "chat_completions",
                hostedWebSearchEnabled = false,
                anthropicVersion = "",
                authMode = ProviderAuthModes.API_KEY,
                allowInsecureHttp = true,
            ),
        )
        db.providerDao().upsertModels(
            listOf(
                ProviderModelEntity(
                    id = "magpie-1::workbuddy@acctA/claude-sonnet",
                    providerId = "magpie-1",
                    modelId = "workbuddy@acctA/claude-sonnet",
                    displayName = "Claude Sonnet",
                    isEnabled = true,
                    isBuiltIn = false,
                    sortOrder = 0,
                    ownedBy = "workbuddy",
                    contextWindow = 200_000,
                    contextWindowOverride = null,
                    inputModalitiesJson = "[\"text\"]",
                    outputModalitiesJson = "[\"text\"]",
                    attachment = null,
                    toolCall = true,
                    tryUnknownCapabilities = false,
                    reasoning = true,
                    reasoningOverride = null,
                    structuredOutput = null,
                    supportsTemperature = null,
                    customHeadersJson = "[]",
                    customBodyJson = "[]",
                    source = ModelSource.REMOTE.name,
                    createdAt = 100L,
                    supportsImageEditing = false,
                    upstreamProviderName = "WorkBuddy 国内 · 账号A",
                    upstreamAccountCount = 2,
                    upstreamAccountPinsJson = "[\"acctA\",\"acctB\"]",
                ),
            ),
        )

        DatabaseRegistry.closeAllForTests(context)
        val reopened = NexoCoreDatabase.get(context)
        val storedModel = reopened.providerDao().providers().single().toDomain().models.single()
        assertEquals("WorkBuddy 国内 · 账号A", storedModel.upstreamProviderName)
        assertEquals(2, storedModel.upstreamAccountCount)
        assertEquals(listOf("acctA", "acctB"), storedModel.upstreamAccountPins)
    }
}
