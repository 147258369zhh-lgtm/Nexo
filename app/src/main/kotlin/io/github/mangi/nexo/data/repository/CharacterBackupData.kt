package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.db.NexoDatabase

internal object CharacterBackupTransfer : CharacterBackupStore<NexoDatabase>(
    databaseFor = { NexoDatabase.get(it) },
    characterDao = NexoDatabase::characterDao,
    library = CharacterRepository,
    memories = CharacterMemoryRepository,
    merge = { previous, incoming -> mergeBackupMarkdownMemory(previous, incoming) },
)
