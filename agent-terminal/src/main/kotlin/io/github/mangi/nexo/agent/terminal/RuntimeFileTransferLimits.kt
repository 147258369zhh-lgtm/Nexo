package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.data.repository.RuntimeLimitsProvider
import io.github.zhh_lgtm.nexo.workspace.files.FileTransferLimits

object RuntimeFileTransferLimits : FileTransferLimits {
    override val readBytes: Int
        get() = RuntimeLimitsProvider.current().fileReadMaxKb * 1024
    override val writeBytes: Int
        get() = RuntimeLimitsProvider.current().fileWriteMaxKb * 1024
}
