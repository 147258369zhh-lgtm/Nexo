package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import io.github.mangi.nexo.agent.mcp.mcpRuntime
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.storage.NexoRunDatabase

internal fun RecoveredRunInputStore(context: Context): RecoveredRunInputStore {
    val app = context.applicationContext ?: context
    return RecoveredRunInputStore(
        writable = { NexoRunDatabase.get(app).openHelper.writableDatabase },
        readable = { NexoRunDatabase.get(app).openHelper.readableDatabase },
        ledger = NexoExecutionStore.get(app),
        replayVerdict = NexoToolDescriptors::replayVerdict,
        canResumeMcp = mcpRuntime.recovery::isRecoverable,
        hasRememberedPolicy = { ctx, id -> ApprovalLearningStore(ctx).rememberedPolicy(id) != null },
    )
}
