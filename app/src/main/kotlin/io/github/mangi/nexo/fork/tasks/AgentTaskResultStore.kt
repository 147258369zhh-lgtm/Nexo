package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import kotlinx.serialization.json.Json

/** Bind the original wire format without coupling the task scheduler to the runtime implementation. */
internal fun AgentTaskResultStore(context: Context): AgentTaskResultStore = AgentTaskResultStore(
    context,
    encode = { result ->
        require(result is AgentRuntimeWire.RunResult) { "任务回执缺少原始运行结果" }
        require(result.contextSnapshotRef.isBlank())
        Json.encodeToString<AgentRuntimeWire.RunResult>(result)
    },
    decode = { body ->
        Json.decodeFromString<AgentRuntimeWire.RunResult>(body).also { require(it.contextSnapshotRef.isBlank()) }
    },
)
