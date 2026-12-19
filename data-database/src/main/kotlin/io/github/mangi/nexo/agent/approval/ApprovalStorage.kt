package io.github.mangi.nexo.agent.approval

import android.content.Context
import io.github.mangi.nexo.storage.NexoRunDatabase

fun ApprovalLearningStore(context: Context): ApprovalLearningStore =
    ApprovalLearningStore(context, executionAudit(context))

fun executionAudit(context: Context) = journal(context, "execution")

fun pluginBridgeAudit(context: Context) = journal(context, "plugin_bridge")

private fun journal(context: Context, channel: String): ApprovalAuditJournal<NexoRunDatabase> {
    val app = context.applicationContext ?: context
    return ApprovalAuditJournal({ NexoRunDatabase.get(app) }, NexoRunDatabase::approvalAuditDao, channel)
}
