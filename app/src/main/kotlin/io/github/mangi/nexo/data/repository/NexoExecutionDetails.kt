package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.agent.capability.NexoToolEffectClassifier
import io.github.mangi.nexo.agent.workflow.WorkflowRevisionStore

/** Keep the current database and effect policy under the application lifecycle. */
internal class NexoExecutionDetails(context: Context) : ExecutionItemHistory(
    ledger = { NexoExecutionStore.get(context.applicationContext) },
    revisions = WorkflowRevisionStore(context),
    classify = NexoToolEffectClassifier::classify,
    replayPolicy = NexoToolEffectClassifier::replayPolicy,
)
