package io.github.mangi.nexo.application.memory

import io.github.mangi.nexo.agent.memory.MemoryEmbeddingProvider
import android.content.Context
import io.github.mangi.nexo.agent.memory.ColorOsBreenoMemorySyncScheduler
import io.github.mangi.nexo.agent.memory.ColorOsBreenoMemorySyncService
import io.github.mangi.nexo.agent.memory.LocalEmbeddingMemoryProvider
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingRegistry
import io.github.mangi.nexo.agent.memory.MemoryReviewRepository
import io.github.mangi.nexo.agent.memory.NexoMemoryWorkspace
import io.github.mangi.nexo.agent.memory.PersonaMarkdownSnapshot
import io.github.mangi.nexo.agent.model.LocalEmbeddingRuntime
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.fork.learning.LearningDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Application-layer facade for the 3-Layer Memory workspace UI.
 * Keeps UI screens free of direct database, DAO, and DataStore references.
 */
internal class MemoryWorkspaceFacade(
    context: Context,
) : MemoryWorkspace() {
    private val appContext = context.applicationContext
    private val database: LearningDatabase by lazy { LearningDatabase.get(appContext) }
    override val repository: MemoryReviewRepository by lazy { MemoryReviewRepository(database) }
    override val breenoSyncService: ColorOsBreenoMemorySyncService by lazy {
        ColorOsBreenoMemorySyncService(appContext, database)
    }

    override fun memoryDao() = database.memoryDao()
    override fun embeddingProvider() = MemoryEmbeddingRegistry.provider ?: MemoryEmbeddingRegistry.installDefault(appContext)
    override fun isLocalProvider(provider: MemoryEmbeddingProvider) = provider is LocalEmbeddingMemoryProvider
    override fun installedModelName() = LocalEmbeddingMemoryProvider.resolveInstalledEmbeddingRecord(appContext)?.displayName
    override fun localModelName(id: String) = LocalEmbeddingRuntime.resolveRecord(id)?.displayName
    override suspend fun <T> exclusive(block: suspend () -> T): T = NexoBackupOperations.exclusive(block = block)

    suspend fun readPersonaMarkdown(): PersonaMarkdownSnapshot = withContext(Dispatchers.IO) {
        NexoMemoryWorkspace.personaMarkdownSnapshot(appContext)
    }

    suspend fun savePersonaMarkdown(markdown: String): Result<PersonaMarkdownSnapshot> = withContext(Dispatchers.IO) {
        NexoMemoryWorkspace.savePersonaMarkdown(appContext, markdown)
    }

    fun enqueueBreenoManualSync() {
        ColorOsBreenoMemorySyncScheduler.enqueueManualSync(appContext)
    }
}
