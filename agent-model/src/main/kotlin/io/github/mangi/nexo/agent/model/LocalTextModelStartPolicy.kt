package io.github.mangi.nexo.agent.model

/** Prevents chat inference from implicitly loading a local text model. */
object AgentModelLocalTextModelStartPolicy {
    const val NOT_STARTED = "LOCAL_TEXT_MODEL_NOT_STARTED"
    const val START_REQUIRED = "请先在本地模型页面手动启动此文字模型，再开始会话。"

    fun requireStarted(activeRecordId: String?, requestedRecordId: String) {
        check(activeRecordId == requestedRecordId) { "$NOT_STARTED: $START_REQUIRED" }
    }
}
