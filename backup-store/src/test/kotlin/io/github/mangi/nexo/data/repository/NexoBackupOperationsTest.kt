package io.github.mangi.nexo.data.repository

import android.app.Application
import io.github.mangi.nexo.application.backup.NexoRestoreLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NexoBackupOperationsTest {
    @Test fun cancellationReleasesTheSharedGateAndBackupFlag() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val backup = launch {
            NexoBackupOperations.exclusive(backup = true) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        try {
            entered.await()
            assertTrue(NexoBackupOperations.dataOperationActive)
            val failure = runCatching { NexoBackupOperations.exclusive {} }.exceptionOrNull()
            assertTrue(failure is NexoBackupBusyException)
            assertTrue(NexoBackupOperations.dataOperationActive)
        } finally {
            backup.cancelAndJoin()
        }
        NexoBackupOperations.exclusive { assertFalse(NexoBackupOperations.dataOperationActive) }
    }

    @Test fun restoreThenLocalRunsAreCheckedBeforeTheRuntimeQuery() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        try {
            for (state in listOf(NexoRestoreLock.STATE_PENDING, NexoRestoreLock.STATE_APPLYING)) {
                NexoRestoreLock.writeState(context, state)
                val failure = runCatching {
                    NexoBackupOperations.requireIdle(context, { error("local") }) { error("runtime") }
                }.exceptionOrNull()
                assertEquals("有待应用的恢复，请先重启完成恢复", failure?.message)
            }
            NexoRestoreLock.writeState(context, NexoRestoreLock.STATE_COMMITTED)
            val local = runCatching {
                NexoBackupOperations.requireIdle(context, { 1 }) { error("runtime") }
            }.exceptionOrNull()
            assertEquals("请等待 Agent 任务结束后再备份", local?.message)
            for (snapshot in listOf(null, setOf("run"))) {
                val failure = runCatching {
                    NexoBackupOperations.requireIdle(context, { 0 }) { snapshot }
                }.exceptionOrNull()
                assertEquals("Agent 正在运行或状态不可用，稍后重试", failure?.message)
            }
            NexoBackupOperations.requireIdle(context, { 0 }) { emptySet() }
        } finally {
            NexoRestoreLock.deleteState(context)
        }
    }
}
