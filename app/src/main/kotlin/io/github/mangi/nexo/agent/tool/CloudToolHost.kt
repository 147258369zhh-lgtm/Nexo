package io.github.mangi.nexo.agent.tool

import android.content.Context
import io.github.mangi.nexo.agent.cloud.CloudApiException
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.data.model.ImageModelBinding
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.SubjectFilesRepository
import org.json.JSONObject

internal object AgentCloudTools {
    suspend fun execute(context: Context, call: AgentToolProtocol.ToolCall, args: JSONObject,
        subjectType: String?, subjectId: String?, projectWorkspace: String?,
        pinnedImageModel: ImageModelBinding? = null, directVideo: Boolean = false,
        screenImage: AgentToolProtocol.ModelImage? = null): AgentToolProtocol.ToolResult {
        val controller = RuntimeInvocationScope.controller ?: throw CloudApiException("run_context_required")
        return CloudToolExecution.execute(
            context, call, args, subjectType, subjectId, projectWorkspace,
            controller, SubjectFilesRepository, CloudToolsSettingsRepository::resolveRuntimeConfig,
            pinnedImageModel, directVideo, screenImage,
        )
    }
}
