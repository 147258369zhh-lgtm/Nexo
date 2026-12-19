package io.github.mangi.nexo.agent.memory.kb

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.Reader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun Reader.readPrefix(maxChars: Int, drain: Boolean = false): String {
    val result = StringBuilder()
    val buffer = CharArray(8192)
    while (drain || result.length < maxChars) {
        val want = if (drain) buffer.size else minOf(buffer.size, maxChars - result.length)
        val count = read(buffer, 0, want)
        if (count < 0) break
        if (count == 0) throw IOException("Reader returned no data")
        result.append(buffer, 0, minOf(count, maxChars - result.length))
    }
    return result.toString()
}

/** Leave at most one overflow byte on the first pass. Never attempt to parse a truncated container. */
internal suspend fun stageDocument(
    destination: File, limit: Long, open: () -> InputStream?,
): Boolean {
    var complete = false
    try {
        currentCoroutineContext().ensureActive()
        val input = open() ?: return false
        input.use {
            destination.outputStream().use { output ->
                val bytes = ByteArray(32 * 1024)
                var remaining = limit
                while (remaining > 0) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(bytes, 0, minOf(remaining, bytes.size.toLong()).toInt())
                    if (n < 0) break
                    if (n == 0) throw IOException("Stream returned no data")
                    output.write(bytes, 0, n)
                    remaining -= n
                }
            }
        }
        currentCoroutineContext().ensureActive()
        complete = true
        return true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IOException) {
        return false
    } catch (_: SecurityException) {
        return false
    } finally {
        if (!complete) destination.delete()
    }
}
