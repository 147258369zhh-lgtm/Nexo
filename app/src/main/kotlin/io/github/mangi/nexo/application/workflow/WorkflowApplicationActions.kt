package io.github.mangi.nexo.application.workflow

import android.content.Context
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.zhh_lgtm.nexo.application.api.WorkflowActor
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Application-layer boundary for user-initiated workflow state actions from UI surfaces. */
internal object WorkflowApplicationActions {
    suspend fun dismissCard(context: Context, scopeId: String) = withContext(Dispatchers.IO) {
        GoalPlanNotepadStore.get(context.applicationContext).clearChecklist(scopeId)
    }

    suspend fun setMode(context: Context, scopeId: String, mode: WorkflowMode): WorkflowSnapshot = withContext(Dispatchers.IO) {
        GoalPlanNotepadStore.get(context.applicationContext).setMode(scopeId, mode)
    }

    suspend fun saveUserNotepad(
        context: Context,
        scopeId: String,
        expectedRevision: Long,
        content: String,
    ): JSONObject = withContext(Dispatchers.IO) {
        GoalPlanNotepadStore.get(context.applicationContext).notepadManage(
            scopeId = scopeId,
            arguments = JSONObject()
                .put("action", "replace")
                .put("expected_revision", expectedRevision)
                .put("content", content),
            actor = WorkflowActor.USER,
        )
    }
}
