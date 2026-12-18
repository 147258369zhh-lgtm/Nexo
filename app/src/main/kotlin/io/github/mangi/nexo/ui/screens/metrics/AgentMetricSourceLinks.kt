package io.github.mangi.nexo.ui.screens.metrics

import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.mangi.nexo.R
import io.github.mangi.nexo.application.metrics.RunMetricsActions
import io.github.zhh_lgtm.nexo.metrics.MetricRun
import kotlinx.coroutines.flow.flowOf
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference

@Composable
internal fun AgentMetricSourceLinks(record: MetricRun, onOpenConversation: (String) -> Unit,
    onOpenMeeting: (String) -> Unit, onOpenTasks: () -> Unit) {
    val context = LocalContext.current
    val chatExists by remember(context, record.conversationId) {
        if (record.conversationId.isBlank()) flowOf(false)
        else RunMetricsActions.conversationExistsFlow(context, record.conversationId)
    }.collectAsStateWithLifecycle(initialValue = false)
    val roomExists by remember(context, record.roomId) {
        if (record.roomId.isBlank()) flowOf(false)
        else RunMetricsActions.meetingExistsFlow(context, record.roomId)
    }.collectAsStateWithLifecycle(initialValue = false)
    if (record.conversationId.isNotBlank()) ArrowPreference(title = stringResource(R.string.metrics_open_chat),
        summary = if (chatExists) null else stringResource(R.string.metrics_source_unavailable), enabled = chatExists,
        onClick = { onOpenConversation(record.conversationId) })
    if (record.roomId.isNotBlank()) ArrowPreference(title = stringResource(R.string.metrics_open_meeting),
        summary = if (roomExists) null else stringResource(R.string.metrics_source_unavailable), enabled = roomExists,
        onClick = { onOpenMeeting(record.roomId) })
    if (record.taskId.isNotBlank()) ArrowPreference(title = stringResource(R.string.metrics_open_tasks), onClick = onOpenTasks)
}
