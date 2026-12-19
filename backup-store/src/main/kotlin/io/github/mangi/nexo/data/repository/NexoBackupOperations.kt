package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.application.backup.NexoRestoreLock
import kotlinx.coroutines.sync.Mutex

object NexoBackupOperations {
    private val mutex = Mutex()
    @Volatile var dataOperationActive: Boolean = false
        private set
    suspend fun <T> exclusive(backup: Boolean = false, block: suspend () -> T): T {
        if (!mutex.tryLock()) throw NexoBackupBusyException()
        if (backup) dataOperationActive = true
        try {
            return block()
        } finally {
            if (backup) dataOperationActive = false
            mutex.unlock()
        }
    }

    /** A null runtime snapshot means the service could not establish that it is idle. */
    suspend fun requireIdle(
        context: Context,
        localActiveRuns: () -> Int,
        queryActiveRunIds: suspend () -> Set<String>?,
    ) {
        check(!NexoRestoreLock.hasPendingRestore(context)) { "有待应用的恢复，请先重启完成恢复" }
        check(localActiveRuns() == 0) { "请等待 Agent 任务结束后再备份" }
        check(queryActiveRunIds()?.isEmpty() == true) { "Agent 正在运行或状态不可用，稍后重试" }
    }
}

class NexoBackupBusyException internal constructor() : IllegalStateException("备份、恢复或记忆整理正在进行，请稍后再试")
