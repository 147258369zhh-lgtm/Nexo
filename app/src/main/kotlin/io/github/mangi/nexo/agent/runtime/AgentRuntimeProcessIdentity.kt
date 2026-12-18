package io.github.mangi.nexo.agent.runtime

/** 记录 checkpoint 的创建进程，仅供诊断；恢复状态由 Runtime 对账决定。 */
internal object AgentRuntimeProcessIdentity {
    val id: String
        get() = io.github.zhh_lgtm.nexo.run.AgentRunProcessIdentity.id
}
