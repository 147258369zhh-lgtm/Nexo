package io.github.mangi.nexo.agent.memory.kb

import io.github.mangi.nexo.agent.memory.MemoryEmbeddingRegistry
import io.github.mangi.nexo.storage.NexoCoreDatabase

internal object KnowledgeBaseRepository : KnowledgeWorkspace<NexoCoreDatabase>(
    database = { context -> NexoCoreDatabase.get(context.applicationContext) },
    tables = NexoCoreDatabase::knowledgeBaseDao,
    embedding = { MemoryEmbeddingRegistry.provider },
)

internal val KnowledgeBaseTools = KnowledgeBaseRepository.tools
