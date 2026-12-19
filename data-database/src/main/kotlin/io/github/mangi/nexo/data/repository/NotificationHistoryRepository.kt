package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.storage.NexoAutomationDatabase

class NotificationHistoryRepository(context: Context) : NotificationHistoryStore<NexoAutomationDatabase>(
    context, { NexoAutomationDatabase.get(it) }, NexoAutomationDatabase::notificationHistoryDao,
)
