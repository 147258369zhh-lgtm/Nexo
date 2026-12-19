package io.github.mangi.nexo.data.repository

/** `206 Partial Content` 返回的区间，用于确认服务器真的从我们要求的位置续传。 */
data class HttpContentRange(val start: Long, val end: Long, val total: Long?)

fun parseContentRange(header: String?): HttpContentRange? {
    val match = Regex("""bytes[ \t]+([0-9]+)-([0-9]+)/([0-9]+|\*)""", RegexOption.IGNORE_CASE)
        .matchEntire(header?.trim().orEmpty()) ?: return null
    val start = match.groupValues[1].toLongOrNull() ?: return null
    val end = match.groupValues[2].toLongOrNull() ?: return null
    val totalText = match.groupValues[3]
    val total = if (totalText == "*") null else totalText.toLongOrNull() ?: return null
    if (end < start || total != null && end >= total) return null
    return HttpContentRange(start, end, total)
}

/** 一次 HTTP 响应应当如何写盘：追加到续传文件、清空重下、还是判定失败。 */
sealed interface DownloadResponsePlan {
    data class Append(val offset: Long, val totalBytes: Long?) : DownloadResponsePlan
    data class Restart(val totalBytes: Long?, val reason: String) : DownloadResponsePlan
    data class Fail(
        val message: String,
        val retryable: Boolean,
        val discardPartial: Boolean = false,
    ) : DownloadResponsePlan
}

/**
 * 决定下载响应的落盘方式。纯函数，便于在 JVM 单元测试里覆盖 200/206/416 与各种异常响应。
 */
fun planDownloadResponse(
    statusCode: Int,
    requestedOffset: Long,
    contentRange: HttpContentRange?,
    contentLength: Long?,
    expectedSize: Long?,
    maxBytes: Long = MAX_LOCAL_MODEL_BYTES,
): DownloadResponsePlan {
    if (statusCode == 416 && requestedOffset > 0) {
        // 临时文件已经不比服务器文件短（通常是上次其实下完了），清空后重下最稳妥。
        return DownloadResponsePlan.Restart(
            totalBytes = expectedSize,
            reason = "临时文件已到达服务器末尾，已清除并重新下载",
        )
    }
    if (statusCode == 200) {
        val total = contentLength ?: expectedSize
        sizeProblem(total, expectedSize, maxBytes)?.let { return it }
        return DownloadResponsePlan.Restart(
            totalBytes = total,
            reason = "服务器未提供可续传区间，已从头下载",
        )
    }
    if (statusCode == 206) {
        val range = contentRange ?: return DownloadResponsePlan.Fail(
            "服务器续传响应缺少 Content-Range，已清除临时文件并重新下载",
            retryable = true,
            discardPartial = true,
        )
        if (range.start != requestedOffset) {
            return DownloadResponsePlan.Fail(
                "服务器返回的续传区间与请求不一致，已清除临时文件并重新下载",
                retryable = true,
                discardPartial = true,
            )
        }
        val total = range.total ?: expectedSize
        if (requestedOffset < 0 || range.end < range.start || range.end >= maxBytes ||
            total == null || range.end >= total ||
            contentLength != null && contentLength != range.end - range.start + 1
        ) {
            return DownloadResponsePlan.Fail("模型下载区间或长度无效", retryable = true, discardPartial = true)
        }
        sizeProblem(total, expectedSize, maxBytes)?.let { return it }
        return DownloadResponsePlan.Append(offset = requestedOffset, totalBytes = total)
    }
    if (statusCode in 200..299) {
        return DownloadResponsePlan.Fail("下载服务器返回了不支持的 HTTP $statusCode", retryable = false)
    }
    val retryable = statusCode == 408 || statusCode == 429 || statusCode >= 500
    return DownloadResponsePlan.Fail("下载服务器返回 HTTP $statusCode", retryable = retryable)
}

private fun sizeProblem(total: Long?, expectedSize: Long?, maxBytes: Long): DownloadResponsePlan.Fail? {
    if (total == null) return null
    if (total <= 0) {
        return DownloadResponsePlan.Fail("服务器声明的模型文件为空", retryable = false, discardPartial = true)
    }
    if (total > maxBytes) {
        return DownloadResponsePlan.Fail("模型文件超过 8 GiB 安全上限", retryable = false, discardPartial = true)
    }
    if (expectedSize != null && expectedSize > 0 && total != expectedSize) {
        return DownloadResponsePlan.Fail(
            "服务器文件大小与预设不一致，请核对下载地址",
            retryable = false,
            discardPartial = true,
        )
    }
    return null
}

/** 下载/导入前需要预留的空间：文件本身加上 5%（至少 64 MiB）的落盘余量。 */
fun requiredFreeBytes(totalBytes: Long?, minimumHeadroom: Long = 64L * 1024 * 1024): Long? =
    totalBytes?.takeIf { it > 0 }?.let { it + maxOf(minimumHeadroom, it / 20).coerceAtMost(Long.MAX_VALUE - it) }

/** 识别被保存成模型扩展名的网页/JSON（模型库登录页、错误页最常见）。 */
fun looksLikeTextPayload(prefix: ByteArray): Boolean {
    if (prefix.isEmpty()) return false
    var start = 0
    if (prefix.size >= 3 &&
        prefix[0] == 0xEF.toByte() &&
        prefix[1] == 0xBB.toByte() &&
        prefix[2] == 0xBF.toByte()
    ) {
        start = 3
    }
    val sample = prefix.copyOfRange(start, prefix.size)
    if (sample.any { (it.toInt() and 0xFF) < 0x09 }) return false
    val text = sample.toString(Charsets.UTF_8).trimStart()
    return text.startsWith("<") || text.startsWith("{") || text.startsWith("[")
}
