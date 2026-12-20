package io.github.mangi.nexo.core

import java.io.File
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** Reports low space before a write without preventing the operation. */
object StoragePressure {
    const val WARNING_THRESHOLD_BYTES = 2L * 1024 * 1024 * 1024

    data class Warning(val directory: File, val availableBytes: Long, val expectedBytes: Long?) {
        val message: String get() = "存储空间不足 2 GiB，剩余 ${availableBytes / (1024 * 1024)} MiB。保存可能失败，请及时清理空间。"
    }

    private val mutableWarnings = MutableSharedFlow<Warning>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val warnings = mutableWarnings.asSharedFlow()

    fun beforeWrite(directory: File, expectedBytes: Long? = null) =
        beforeWrite(directory, expectedBytes) { it.usableSpace }

    fun beforeWrite(directory: File, expectedBytes: Long?, availableSpace: (File) -> Long) {
        val available = availableSpace(directory)
        if (available < WARNING_THRESHOLD_BYTES) {
            mutableWarnings.tryEmit(Warning(directory, available, expectedBytes))
        }
    }
}
