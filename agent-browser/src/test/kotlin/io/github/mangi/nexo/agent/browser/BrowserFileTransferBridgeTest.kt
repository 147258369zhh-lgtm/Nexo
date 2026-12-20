package io.github.mangi.nexo.agent.browser

import android.app.Application
import android.net.Uri
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BrowserFileTransferBridgeTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test fun blobChunksWriteToDiskAndCancelOrRejectWithoutPublishing() {
        val downloads = tempFolder.newFolder("streamed-blobs")
        val bridge = BrowserFileTransferBridge(maxDownloadBytes = 5)
        bridge.setDownloadRootDir(downloads)
        val receiver = BrowserBlobDownloadBridge(bridge) { downloads }
        fun ticket() = receiver.mintRequest("result.bin", "application/octet-stream", "blob:https://example.test/id")
        fun send(id: String, data: String, done: Boolean = false) = receiver.deliverChunk(id, data, done)
        val first = ticket()
        send(first, "YWJj")
        assertEquals(3L, downloads.listFiles()!!.single().length())
        assertTrue(bridge.snapshotDownloads().isEmpty())
        receiver.fail(first, "cancelled")
        assertTrue(downloads.listFiles()!!.isEmpty())
        assertFalse(send(first, "ZA==", true))
        val second = ticket()
        send(second, "YWJj")
        assertFalse(send(second, "YWJj", true))
        assertEquals("DOWNLOAD_TOO_LARGE", bridge.snapshotDownloads().first().error)
        assertTrue(downloads.listFiles()!!.isEmpty())
        val third = ticket()
        send(third, "YWJj")
        assertTrue(send(third, "ZGU=", true))
        assertFalse(send(third, "ZGU=", true))
        assertEquals("abcde", downloads.listFiles()!!.single().readText())
        assertEquals("result.bin", downloads.listFiles()!!.single().name)
    }

    @Test fun blobTicketsExpireAfterInactivityAndResetDiscardsAllPartialFiles() {
        val downloads = tempFolder.newFolder("expire-blobs")
        val bridge = BrowserFileTransferBridge().also { it.setDownloadRootDir(downloads) }
        val receiver = BrowserBlobDownloadBridge(bridge) { downloads }
        val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        fun start(): String = receiver.mintRequest("file.bin", "application/octet-stream", "blob:origin/id")
            .also { assertTrue(receiver.deliverChunk(it, "YWJj", false)) }
        val renewed = start()
        val stale = start()
        looper.idleFor(java.time.Duration.ofSeconds(20))
        assertTrue(receiver.deliverChunk(renewed, "YWJj", false))
        looper.idleFor(java.time.Duration.ofSeconds(11))
        assertEquals(6L, downloads.listFiles()!!.single().length())
        assertFalse(receiver.deliverChunk(stale, "YWJj", true))
        looper.idleFor(java.time.Duration.ofSeconds(20))
        assertTrue(downloads.listFiles()!!.isEmpty())
        val ids = listOf(start(), start())
        receiver.cancelAll()
        ids.forEach { assertFalse(receiver.deliverChunk(it, "YWJj", true)) }
        assertTrue(downloads.listFiles()!!.isEmpty())
        assertTrue(bridge.snapshotDownloads().isEmpty())
    }

    @Test fun dataUrlsPreserveBinaryEscapesAndUtf8AcrossChunkBoundaries() {
        val downloads = tempFolder.newFolder("percent-data")
        val bridge = BrowserFileTransferBridge()
        bridge.setDownloadRootDir(downloads)
        val prefix = "a".repeat(65535)
        val saved = bridge.captureDataUrlDownloadSync("data:application/octet-stream," + prefix + "文字%FF+%00")
        val bytes = (prefix + "文字").toByteArray() + byteArrayOf(-1, 43, 0)
        org.junit.Assert.assertArrayEquals(bytes, File(saved.filePath).readBytes())
        val invalid = bridge.captureDataUrlDownloadSync("data:text/plain,%0")
        assertEquals("DATA_DECODE_FAILED", invalid.error)
        assertEquals(1, downloads.listFiles()!!.size)
    }

    @Test
    fun uploadDefaultAllowsFilesAbove32MiBAndExplicitLimitStillApplies() {
        val workspace = tempFolder.newFolder("large-quota-upload")
        val file = File(workspace, "large.bin")
        java.io.RandomAccessFile(file, "rw").use { it.setLength(33L * 1024 * 1024) }
        val defaultBridge = BrowserFileTransferBridge()
        defaultBridge.setAllowedUploadRoots(listOf(workspace))
        assertTrue(defaultBridge.resolveAuthorizedUploadFile("large.bin").isSuccess)
        var blocks = 0
        val result = defaultBridge.executeUpload(
            JSONObject().put("selector", "#upload").put("path", "large.bin"),
            evaluate = { script ->
                if (script.contains("chunks.push(bytes)")) {
                    assertTrue(script.contains("new Blob([bytes])"))
                    blocks++
                }
                JSONObject().put("file_count", 1).put("size_bytes", file.length())
            },
            waitAfterClick = { error("No FileProvider URI") },
        )
        assertEquals("chunked_data_transfer", result.getString("method"))
        assertEquals(44, blocks)
        val limited = BrowserFileTransferBridge(maxDownloadBytes = 1024L, maxUploadBytes = 1024L)
        limited.setAllowedUploadRoots(listOf(workspace))
        assertEquals("UPLOAD_FILE_TOO_LARGE", limited.resolveAuthorizedUploadFile("large.bin").exceptionOrNull()?.message)
    }

    @Test
    fun chunkedUploadRejectsFileThatGrowsPastQuota() {
        val workspace = tempFolder.newFolder("growing-upload")
        val file = File(workspace, "growing.bin")
        val initialSize = BrowserFileTransferBridge.MAX_INLINE_UPLOAD_BYTES + 1
        java.io.RandomAccessFile(file, "rw").use { it.setLength(initialSize) }
        val bridge = BrowserFileTransferBridge(maxDownloadBytes = initialSize, maxUploadBytes = initialSize)
        bridge.setAllowedUploadRoots(listOf(workspace))
        val failure = assertThrows(BrowserSessionFailure::class.java) {
            bridge.executeUpload(JSONObject().put("selector", "#upload").put("path", "growing.bin"), { script ->
                if (script.contains("ready: true")) {
                    java.io.RandomAccessFile(file, "rw").use { it.setLength(initialSize + 1) }
                }
                JSONObject().put("ready", true).put("file_count", 1)
            }, {})
        }
        assertEquals("UPLOAD_NOT_CONSUMED", failure.code)
    }

    @Test
    fun dataUrlPreservesLiteralPlusAndRejectsPayloadOverConfiguredLimit() {
        val downloads = tempFolder.newFolder("data-url-downloads")
        val bridge = BrowserFileTransferBridge(maxDownloadBytes = 4)
        bridge.setDownloadRootDir(downloads)
        val saved = bridge.captureDataUrlDownloadSync("data:text/plain,a+b")
        assertEquals("completed", saved.status)
        assertEquals("a+b", File(saved.filePath).readText())
        val rejected = bridge.captureDataUrlDownloadSync("data:text/plain,12345")
        assertEquals("DOWNLOAD_TOO_LARGE", rejected.error)
    }

    @Test
    fun base64BlobStreamsLargePayloadAndEnforcesRouteQuota() {
        val downloads = tempFolder.newFolder("blob-stream-downloads")
        val payload = ByteArray(17 * 1024 * 1024) { (it % 251).toByte() }
        val encoded = android.util.Base64.encodeToString(payload, android.util.Base64.NO_WRAP)
        val bridge = BrowserFileTransferBridge(maxDownloadBytes = payload.size.toLong())
        bridge.setDownloadRootDir(downloads)
        val saved = bridge.saveBase64Download(encoded, "export.bin", "application/octet-stream", "blob:https://example.test/id")
        assertEquals("completed", saved.status)
        assertEquals(payload.size.toLong(), File(saved.filePath).length())
        assertTrue(File(saved.filePath).readBytes().contentEquals(payload))

        val limited = BrowserFileTransferBridge(maxDownloadBytes = payload.size.toLong() - 1)
        limited.setDownloadRootDir(downloads)
        val rejected = limited.saveBase64Download(encoded, "too-large.bin", sourceUrl = "blob:https://example.test/id")
        assertEquals("DOWNLOAD_TOO_LARGE", rejected.error)
        assertFalse(File(downloads, ".too-large.bin.part").exists())
    }

    @Test
    fun uploadResolutionAllowsWorkspaceFilesAndRejectsTraversalOrOutsideRoots() {
        val workspace = tempFolder.newFolder("workspace")
        val outside = tempFolder.newFolder("outside")
        val allowedFile = File(workspace, "docs/report.pdf").apply {
            parentFile?.mkdirs()
            writeText("pdf-content")
        }
        val secretFile = File(outside, "secret.key").apply { writeText("top-secret") }

        val bridge = BrowserFileTransferBridge()
        // Unconfigured roots must reject.
        assertTrue(bridge.resolveAuthorizedUploadFile(allowedFile.absolutePath).isFailure)

        bridge.setAllowedUploadRoots(listOf(workspace))

        // Relative, guest /workspace/..., and canonical absolute paths inside root succeed.
        assertEquals(allowedFile.canonicalFile, bridge.resolveAuthorizedUploadFile("docs/report.pdf").getOrThrow())
        assertEquals(allowedFile.canonicalFile, bridge.resolveAuthorizedUploadFile("/workspace/docs/report.pdf").getOrThrow())
        assertEquals(allowedFile.canonicalFile, bridge.resolveAuthorizedUploadFile(allowedFile.absolutePath).getOrThrow())

        // Path traversal and outside-root files are strictly rejected with SecurityException.
        val traversal = bridge.resolveAuthorizedUploadFile("../outside/secret.key").exceptionOrNull()
        assertTrue(traversal is SecurityException)

        val outsideErr = bridge.resolveAuthorizedUploadFile(secretFile.absolutePath).exceptionOrNull()
        assertTrue(outsideErr is SecurityException)

        // Empty file rejected.
        File(workspace, "empty.txt").writeBytes(ByteArray(0))
        assertEquals("UPLOAD_FILE_EMPTY", bridge.resolveAuthorizedUploadFile("empty.txt").exceptionOrNull()?.message)

        // Symbolic link escaping workspace root is rejected (when OS permits symlink creation).
        val linkPath = File(workspace, "escape-link.txt").toPath()
        val symlinkCreated = runCatching { Files.createSymbolicLink(linkPath, secretFile.toPath()); true }.getOrDefault(false)
        if (symlinkCreated) {
            assertTrue(bridge.resolveAuthorizedUploadFile("escape-link.txt").exceptionOrNull() is SecurityException)
        }
    }

    @Test
    fun armedFileChooserUploadIsSingleUseAndRespectsExpiry() {
        val bridge = BrowserFileTransferBridge()
        val uri = Uri.parse("file:///workspace/sample.png")
        bridge.armFileChooserUpload(arrayOf(uri), ttlMs = 5_000L)

        val consumed = bridge.consumeArmedUpload()
        assertNotNull(consumed)
        assertEquals(1, consumed!!.size)
        assertEquals(uri, consumed[0])
        assertNull(bridge.consumeArmedUpload())

        bridge.armFileChooserUpload(arrayOf(uri), ttlMs = 1_000L)
        assertNull(bridge.consumeArmedUpload(nowMs = System.currentTimeMillis() + 10_000L))
    }

    @Test
    fun sanitizeFileNameStripsTraversalAndInfersExtensionFromMimeType() {
        val bridge = BrowserFileTransferBridge()
        assertEquals("report.pdf", bridge.sanitizeFileName("../../evil/report.pdf", "http://127.0.0.1/dl", "application/pdf"))
        assertEquals("export.csv", bridge.sanitizeFileName(null, "http://127.0.0.1/files/export", "text/csv"))
        assertFalse(bridge.sanitizeFileName("a\\..\\b\u0000c.txt", "http://127.0.0.1/", "text/plain").contains(".."))
    }

    @Test
    fun downloadStreamsBeyond32MiBAndHonorsConfiguredQuota() {
        val downloadsDir = tempFolder.newFolder("large-downloads")
        val size = 33L * 1024 * 1024
        val bridge = BrowserFileTransferBridge(maxDownloadBytes = size)
        bridge.setDownloadRootDir(downloadsDir)
        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            val serverThread = Thread {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val output = socket.getOutputStream()
                    output.write("HTTP/1.1 200 OK\r\nContent-Length: $size\r\nConnection: close\r\n\r\n".toByteArray())
                    val chunk = ByteArray(64 * 1024)
                    repeat((size / chunk.size).toInt()) { output.write(chunk) }
                }
            }.apply { isDaemon = true; start() }
            val result = bridge.captureDownloadSync("http://127.0.0.1:${server.localPort}/large.bin")
            serverThread.join(10_000L)
            assertEquals("completed", result.status)
            assertEquals(size, result.sizeBytes)
            assertEquals(size, File(result.filePath).length())
        }
        val limited = BrowserFileTransferBridge(maxDownloadBytes = size - 1)
        limited.setDownloadRootDir(downloadsDir)
        val rejected = limited.captureDownloadSync("http://127.0.0.1:1/large.bin", contentLength = size)
        assertEquals("failed", rejected.status)
        assertEquals("DOWNLOAD_TOO_LARGE", rejected.error)
    }

    @Test
    fun captureDownloadSavesIntoWorkspaceDirSendsSameOriginCookieAndNotifiesCallback() {
        val downloadsDir = tempFolder.newFolder("downloads")
        val bridge = BrowserFileTransferBridge(maxDownloadBytes = 1024L)
        bridge.setDownloadRootDir(downloadsDir)
        val callbackRecord = AtomicReference<BrowserDownloadRecord?>()
        bridge.setOnDownloadCompletedListener { callbackRecord.set(it) }

        val receivedCookie = AtomicReference<String?>()
        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            val port = server.localPort
            val serverThread = Thread {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Cookie:", ignoreCase = true)) {
                            receivedCookie.set(line.substringAfter(":").trim())
                        }
                    }
                    val body = "hello-nexo-download".toByteArray(Charsets.UTF_8)
                    val response = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: text/plain\r\n")
                        append("Content-Length: ${body.size}\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    socket.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                    socket.getOutputStream().write(body)
                    socket.getOutputStream().flush()
                }
            }.apply { isDaemon = true; start() }

            val record = bridge.captureDownloadSync(
                url = "http://127.0.0.1:$port/files/notes",
                contentDisposition = """attachment; filename="../nested/report.txt"""",
                mimeType = "text/plain",
                cookieProvider = { "sid=demo123" },
            )
            serverThread.join(2_000L)

            assertEquals("completed", record.status)
            assertEquals("report.txt", record.fileName)
            assertEquals("sid=demo123", receivedCookie.get())
            assertEquals(record, callbackRecord.get())
            val savedFile = File(record.filePath)
            assertTrue(savedFile.canonicalPath.startsWith(downloadsDir.canonicalPath))
            assertEquals("hello-nexo-download", savedFile.readText())
            assertEquals(1, bridge.snapshotDownloads().size)
        }

        // Forbidden plugin host & non-HTTP schemes are rejected cleanly.
        val forbidden = bridge.captureDownloadSync(url = "https://auth.plugin.nexo.local/secret.json")
        assertEquals("failed", forbidden.status)
        assertEquals("FORBIDDEN_HOST", forbidden.error)

        val badScheme = bridge.captureDownloadSync(url = "file:///etc/passwd")
        assertEquals("failed", badScheme.status)
        assertEquals("UNSUPPORTED_SCHEME", badScheme.error)
    }

    @Test
    fun largeFileUploadRequiresFileChooserConsumptionOrSafeChunkedTransferAndNeverLeaksArmedUpload() {
        val workspace = tempFolder.newFolder("large-upload-ws")
        val largeFile = File(workspace, "video.bin").apply {
            writeBytes(ByteArray((BrowserFileTransferBridge.MAX_INLINE_UPLOAD_BYTES + 1024L).toInt()) { (it % 251).toByte() })
        }
        val bridge = BrowserFileTransferBridge()
        bridge.setAllowedUploadRoots(listOf(workspace))
        bridge.setUploadUriProvider { file -> Uri.parse("content://io.github.zhh_lgtm.nexo.files/terminal_workspace/${file.name}") }

        // 1. FileChooser consumes the armed content:// URI -> succeeds with method=file_chooser and leaves nothing armed.
        val consumedUris = AtomicReference<Array<Uri>?>(null)
        val okChooser = bridge.executeUpload(
            args = JSONObject().put("selector", "#upload").put("path", "/workspace/video.bin"),
            evaluate = { JSONObject().put("clicked", true) },
            waitAfterClick = { consumedUris.set(bridge.consumeArmedUpload()) },
        )
        assertEquals("file_chooser", okChooser.getString("method"))
        assertTrue(okChooser.getBoolean("consumed"))
        assertEquals("content", consumedUris.get()?.single()?.scheme)
        assertFalse(bridge.hasArmedUpload())

        // 2. FileChooser NOT consumed -> armed upload is immediately cleared in finally and safe chunked DataTransfer succeeds.
        val chunkCalls = AtomicInteger(0)
        val chunkedRes = bridge.executeUpload(
            args = JSONObject().put("selector", "#upload").put("path", "/workspace/video.bin"),
            evaluate = { script ->
                when {
                    script.contains("window.__nexoUploadChunks") && script.contains("ready: true") -> {
                        assertFalse("Unconsumed armed upload must be cleared before fallback", bridge.hasArmedUpload())
                        JSONObject().put("ready", true)
                    }
                    script.contains("chunks.push(bytes)") -> {
                        chunkCalls.incrementAndGet()
                        JSONObject().put("chunk_count", chunkCalls.get())
                    }
                    script.contains("new File(chunks") ->
                        JSONObject().put("file_name", largeFile.name).put("size_bytes", largeFile.length()).put("file_count", 1)
                    else -> JSONObject().put("clicked", true)
                }
            },
            waitAfterClick = { /* FileChooser blocked by Chromium */ },
        )
        assertEquals("chunked_data_transfer", chunkedRes.getString("method"))
        assertTrue(chunkedRes.getBoolean("consumed"))
        assertTrue("Large file should be split into multiple chunks", chunkCalls.get() >= 5)
        assertFalse(bridge.hasArmedUpload())

        // 3. FileChooser NOT consumed AND target is not an <input type=file> -> fails with UPLOAD_NOT_CONSUMED and clears armedUpload.
        val failure = assertThrows(BrowserSessionFailure::class.java) {
            bridge.executeUpload(
                args = JSONObject().put("selector", "#custom-btn").put("path", "/workspace/video.bin"),
                evaluate = { script ->
                    if (script.contains("window.__nexoUploadChunks") && script.contains("ready: true")) {
                        throw BrowserSessionFailure("SCRIPT_FAILED", "目标元素不是文件上传输入框")
                    }
                    JSONObject().put("clicked", true)
                },
                waitAfterClick = { /* not consumed */ },
            )
        }
        assertEquals("UPLOAD_NOT_CONSUMED", failure.code)
        assertFalse("Armed upload must never leak on failure", bridge.hasArmedUpload())
    }
}
