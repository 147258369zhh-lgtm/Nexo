package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.mnn.MnnModelPackage
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalModelIntegrityTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun partialResponsesNeedConsistentBoundsAndKnownSize() {
        assertNull(parseContentRange("bytesNobody 0-1/2"))
        assertNull(parseContentRange("bytes 0-1/invalid"))
        assertNull(parseContentRange("bytes 0-2/2"))
        val range = parseContentRange("bytes 8-9/*")
        assertTrue(planDownloadResponse(206, 8, range, 2, null) is DownloadResponsePlan.Fail)
        assertTrue(planDownloadResponse(206, 8, range, 1, 10) is DownloadResponsePlan.Fail)
        assertEquals(DownloadResponsePlan.Append(8, 10), planDownloadResponse(206, 8, range, 2, 10))
        assertEquals(Long.MAX_VALUE, requiredFreeBytes(Long.MAX_VALUE))
    }

    @Test fun invalidCatalogEntriesCannotOverwriteAnIndexOrEscapeTheDirectory() {
        val index = folder.newFile("index.json").apply { writeText("{}") }
        val disk = LocalModelCatalogDisk(index, Json)
        val row = LocalModelRecord(
            id = "fixture", displayName = "Test", fileName = "../other",
            format = LocalModelFormat.ONNX, sizeBytes = 3, sha256 = "abc",
        )
        val valid = row.copy(fileName = "file")
        for (models in listOf(listOf(row), listOf(valid, valid))) {
            val failure = runCatching { disk.write(LocalModelCatalog(models = models)) }
            assertTrue(failure.exceptionOrNull() is LocalModelException)
            assertEquals("{}", index.readText())
        }
        assertTrue(runCatching { LocalModelFiles.child(folder.root, "..") }.isFailure)
        assertTrue(runCatching { LocalModelFiles.child(folder.root, "../other") }.isFailure)
    }

    @Test fun failedIndexCommitRestoresTheSourceAndNeverClobbersAnExistingFile() {
        val from = folder.newFile("a").apply { writeText("payload") }
        val target = folder.root.resolve("b")
        val failure = runCatching { moveWithRollback(from, target) { error("index failure") } }
        assertEquals("index failure", failure.exceptionOrNull()?.message)
        assertFalse(target.exists())
        assertEquals("payload", from.readText())
        target.writeText("existing")
        assertTrue(runCatching { moveWithRollback(from, target) {} }.isFailure)
        assertEquals("existing", target.readText())
        assertEquals("payload", from.readText())
    }

    @Test fun rejectLocalLookingDomainsAndCrossEndpointCredentials() {
        assertTrue(runCatching { localServiceEndpoint("https://127.0.0.1.example.org/v1") }.isFailure)
        val provider = CustomProviderSetting(
            id = "fixture", name = "local", baseUrl = "http://127.0.0.1:9379/v1", apiKey = "test",
            sourceType = "custom", endpointMode = OpenAiEndpointMode.CHAT_COMPLETIONS,
            isEnabled = true, isBuiltIn = false,
        )
        requireMatchingProvider("http://127.0.0.1:9379/v1/chat/completions", provider)
        assertTrue(runCatching { requireMatchingProvider("http://127.0.0.1:9380/v1", provider) }.isFailure)
        assertTrue(runCatching { requireMatchingProvider("http://127.0.0.1:9379/other", provider) }.isFailure)
    }

    @Test fun directoryVerificationCanStopInsideALargeWeightFile() {
        folder.newFile("llm.mnn.weight").writeBytes(ByteArray(1024 * 1024))
        assertEquals(MnnModelPackage.sha256(folder.root), MnnModelPackage.sha256(folder.root) {})
        var checks = 0
        val failure = runCatching {
            MnnModelPackage.sha256(folder.root) {
                if (++checks == 4) throw CancellationException("stop")
            }
        }
        assertTrue(failure.exceptionOrNull() is CancellationException)
    }

    @Test fun cancelledVerificationStopsBeforeHashing() {
        val file = folder.newFile("artifact").apply { writeText("test") }
        val failure = runCatching { LocalModelFiles.sha256(file) { throw CancellationException("stop") } }
        assertTrue(failure.exceptionOrNull() is CancellationException)
    }
}
