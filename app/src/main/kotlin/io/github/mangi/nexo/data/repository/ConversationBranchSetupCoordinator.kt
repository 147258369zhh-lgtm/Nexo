package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.fork.conversations.ConversationExtensionRepository
import io.github.mangi.nexo.fork.projects.ProjectRepository

internal object ConversationBranchSetupCoordinator : ConversationBranchSetupStore<NexoDatabase>(
    databaseFor = { NexoDatabase.get(it) },
    conversationDao = NexoDatabase::conversationDao,
    extensionDao = NexoDatabase::conversationExtensionDao,
    projectDao = NexoDatabase::projectDao,
    extensions = ConversationExtensionRepository,
    projects = ProjectRepository,
)
