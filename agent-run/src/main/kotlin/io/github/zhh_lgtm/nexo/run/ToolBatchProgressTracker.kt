package io.github.zhh_lgtm.nexo.run

import io.github.zhh_lgtm.nexo.run.RunTurnContinuation.ToolBatchProgress
import java.security.MessageDigest

/** One run, one ordered batch of fingerprints. File checks have their own progress rule. */
class ToolBatchProgressTracker {
    private var previous = emptyList<String>()
    private var count = 0

    fun reset() {
        previous = emptyList()
        count = 0
    }

    fun <T> afterBatch(
        receipts: List<T>,
        fileCheck: (T) -> Boolean,
        name: (T) -> String,
        argumentsDigest: (T) -> String,
        content: (T) -> String,
    ): ToolBatchProgress {
        if (receipts.all(fileCheck)) {
            reset()
            return ToolBatchProgress.CONTINUE
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val batch = receipts.map { receipt ->
            val args = argumentsDigest(receipt)
            if (args.isBlank()) {
                reset()
                return ToolBatchProgress.CONTINUE
            }
            // Compare the whole result without retaining the result or allocating a full encoded copy.
            val result = content(receipt)
            val bytes = ByteArray(4096)
            var used = 0
            for (char in result) {
                bytes[used++] = (char.code ushr 8).toByte()
                bytes[used++] = char.code.toByte()
                if (used == bytes.size) {
                    digest.update(bytes)
                    used = 0
                }
            }
            digest.update(bytes, 0, used)
            val hash = java.util.Base64.getEncoder().encodeToString(digest.digest())
            "${name(receipt)}|$args|$hash"
        }
        count = if (batch == previous) count + 1 else 1
        previous = batch
        return when (count) {
            4 -> ToolBatchProgress.GUIDE
            6 -> ToolBatchProgress.STOP
            else -> ToolBatchProgress.CONTINUE
        }
    }
}
