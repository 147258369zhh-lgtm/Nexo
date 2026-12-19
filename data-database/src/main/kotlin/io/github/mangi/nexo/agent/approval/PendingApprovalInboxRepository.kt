package io.github.mangi.nexo.agent.approval

import android.content.Context
import io.github.mangi.nexo.storage.NexoRunDatabase

fun PendingApprovalInboxRepository(
    context: Context,
    clock: () -> Long = System::currentTimeMillis,
): PendingApprovalInboxRepository {
    val app = context.applicationContext ?: context
    return PendingApprovalInboxRepository(
        dao = { NexoRunDatabase.get(app).pendingApprovalDao() },
        audit = { executionAudit(app).append(it, legacyAudit = null) },
        clock = clock,
    )
}
