package io.github.mangi.nexo.agent.cloud

import android.util.AtomicFile
import java.io.IOException

/** AtomicFile can log a failed rename without throwing. Check the committed file under the caller's lock. */
internal fun AtomicFile.commitRecord(bytes: ByteArray, failureCode: String) {
    try {
        val stream = startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            finishWrite(stream)
        } catch (failure: Exception) {
            failWrite(stream)
            throw failure
        }
        if (!baseFile.isFile || baseFile.length() != bytes.size.toLong() || !baseFile.readBytes().contentEquals(bytes)) {
            throw CloudApiException(failureCode, outcomeUnknown = true)
        }
    } catch (_: IOException) {
        throw CloudApiException(failureCode, outcomeUnknown = true)
    }
}
