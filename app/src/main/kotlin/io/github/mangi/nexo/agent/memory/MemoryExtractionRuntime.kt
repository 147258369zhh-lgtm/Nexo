package io.github.mangi.nexo.agent.memory

import io.github.mangi.nexo.agent.model.ModelConfig
import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeModelTaskKind
import io.github.mangi.nexo.agent.runtime.RuntimeModelTasks

internal fun MemoryAutomaticExtractor.extract(context: Context, config: ModelConfig, text: String, scopeKeys: List<String>,
    controller: AgentRunController, sourceId: String,
    runTask: (io.github.mangi.nexo.agent.runtime.AgentRuntimeWire.RunRequest, AgentRunController) -> io.github.mangi.nexo.agent.runtime.AgentRuntimeWire.RunResult =
        { request, owner -> RuntimeModelTasks.run(context, request, owner) }): List<ExtractedMemory> {
    val instruction = MemoryExtractionPrompts.items(scopeKeys)
    val request = RuntimeModelTasks.request(RuntimeModelTaskKind.MEMORY, config, instruction, text, sourceId,
        projectId = scopeKeys.firstOrNull { it.startsWith("project:") }?.removePrefix("project:"))
    val response = runTask(request, controller)
    RuntimeModelTasks.requireSuccess(response)
    return parse(response.content, text)
}

internal fun MemoryAutomaticExtractor.extractDecisions(
    context: Context,
    config: ModelConfig,
    text: String,
    scopeKeys: List<String>,
    existingMemories: List<MemoryEntry>,
    controller: AgentRunController,
    sourceId: String,
    runTask: (io.github.mangi.nexo.agent.runtime.AgentRuntimeWire.RunRequest, AgentRunController) -> io.github.mangi.nexo.agent.runtime.AgentRuntimeWire.RunResult =
        { request, owner -> RuntimeModelTasks.run(context, request, owner) },
): List<MemoryExtractionDecision> {
    val existingBlock = if (existingMemories.isEmpty()) "（无已有相近记忆）" else existingMemories.take(16).joinToString("\n") {
        "- id=${it.id} | scope=${it.scope} | layer=${it.layer} | tier=${it.resolvedTier().wire} | topic=${it.topic} | content=${it.content.take(240)}"
    }
    val instruction = MemoryExtractionPrompts.decisions(scopeKeys)
    val payloadText = "【已有相近记忆】\n$existingBlock\n\n【待整理原话】\n$text"
    val request = RuntimeModelTasks.request(
        RuntimeModelTaskKind.MEMORY, config, instruction, payloadText, sourceId,
        projectId = scopeKeys.firstOrNull { it.startsWith("project:") }?.removePrefix("project:"),
    )
    val response = runTask(request, controller)
    RuntimeModelTasks.requireSuccess(response)
    return MemoryExtractionPrompts.parseGrounded(response.content, text, existingMemories.take(16))
}
