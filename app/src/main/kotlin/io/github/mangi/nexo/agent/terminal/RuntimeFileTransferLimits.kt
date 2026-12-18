package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore
import io.github.zhh_lgtm.nexo.workspace.files.FileTransferLimits

internal object RuntimeFileTransferLimits : FileTransferLimits {
    override val readBytes: Int
        get() = AgentRuntimeLimitsStore.current().fileReadMaxKb * 1024
    override val writeBytes: Int
        get() = AgentRuntimeLimitsStore.current().fileWriteMaxKb * 1024
}
