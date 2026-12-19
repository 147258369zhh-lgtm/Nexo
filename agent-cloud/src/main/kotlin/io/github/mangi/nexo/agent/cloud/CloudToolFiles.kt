package io.github.mangi.nexo.agent.cloud

import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal fun CloudInputFile.readBounded(controller: CloudCallControl, limit: Long): ByteArray {
    controller.throwIfCancelled()
    if (sizeBytes != null && sizeBytes > limit) throw CloudApiException("file_too_large")
    return open().use { input ->
        val binding = controller.registerCancel { runCatching { input.close() } }
        try {
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(32 * 1024)
            while (true) {
                controller.throwIfCancelled()
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) throw IOException("Cloud input stalled")
                if (bytes.size().toLong() + read > limit) throw CloudApiException("file_too_large")
                bytes.write(buffer, 0, read)
            }
            controller.throwIfStopped()
            if (bytes.size() == 0) throw CloudApiException("empty_input_file")
            bytes.toByteArray()
        } catch (failure: IOException) {
            controller.throwIfStopped()
            throw failure
        } finally {
            binding.close()
        }
    }
}

/** A remote result already exists. Failure to publish locally cannot authorize another submission. */
internal suspend fun CloudToolContext.publishOutput(
    failureCode: String, name: String, mime: String, bytes: ByteArray,
): JSONObject {
    controller.throwIfStopped()
    return checkedPublication(failureCode) { saveOutput(name, mime, bytes) }
}

internal inline fun checkedPublication(failureCode: String, save: () -> JSONObject): JSONObject {
    val receipt = try {
        save()
    } catch (failure: Exception) {
        if (failure is CancellationException || failure is InterruptedException || failure is RunStopSignal) throw failure
        throw CloudApiException(failureCode, outcomeUnknown = true)
    }
    val accepted = if (receipt.has("ok")) receipt.opt("ok") == true
        else !(receipt.opt("artifact_id") as? String).isNullOrBlank()
    if (!accepted) throw CloudApiException(failureCode, outcomeUnknown = true)
    return receipt
}

/** Discard temporary signed links before storing a task response or replaying a legacy record. */
internal fun JSONObject.withoutDocumentUrls(): JSONObject = apply {
    val payload = optJSONObject("result") ?: return@apply
    for (row in listOfNotNull(payload, payload.optJSONObject("result"))) {
        row.remove("markdown_url")
        row.remove("parse_result_url")
    }
}
