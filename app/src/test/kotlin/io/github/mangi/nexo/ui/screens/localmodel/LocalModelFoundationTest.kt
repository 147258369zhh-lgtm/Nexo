package io.github.mangi.nexo.ui.screens.localmodel

import io.github.mangi.nexo.application.localmodel.chooseLocalServerModelId
import io.github.mangi.nexo.data.repository.LocalModelFiles
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelPreset
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.data.repository.endpointRequiresLocalNetworkPermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalModelFoundationTest {
    @Test
    fun presetSourcesPointToSupportedArtifactsAndHaveExpectedMetadata() {
        LocalModelPreset.all.forEach { preset ->
            assertEquals(preset, LocalModelRepository.presetFor(preset.url))
            assertEquals(preset.id, LocalModelRepository.presetFor(" ${preset.url} ")?.id)
            val expectedFormat = if (io.github.mangi.nexo.agent.voice.SpeechModelPackage.isArchive(preset.url)) LocalModelFormat.ONNX else LocalModelFormat.fromFileName(preset.url)
            assertEquals(expectedFormat, LocalModelFiles.formatFromUrl(preset.url))
            assertTrue(preset.expectedSizeBytes?.let { it > 0 } ?: true)
            preset.fallbackUrls.forEach { fallback ->
                assertEquals(preset, LocalModelRepository.presetFor(fallback))
                assertEquals(LocalModelFiles.formatFromUrl(preset.url), LocalModelFiles.formatFromUrl(fallback))
                LocalModelRepository.validateDownloadUrl(fallback)
            }
        }
        LocalModelPreset.all.forEach { preset ->
            assertEquals(64, preset.expectedSha256?.length)
        }
        assertEquals(LocalModelFormat.LITERT_LM, LocalModelFiles.formatFromUrl(LocalModelPreset.Gemma4E2B.url))
        assertEquals(LocalModelFormat.GGUF, LocalModelFiles.formatFromUrl(LocalModelPreset.Qwen25Small.url))
        assertEquals(343_490_560L, LocalModelPreset.Qwen3DynamicInt4.expectedSizeBytes)
        assertEquals(
            "bf1aba9ce8d963124407353c6aa4cbf72eba78db21ae133de983eac672ce83e0",
            LocalModelPreset.Qwen3DynamicInt4.expectedSha256,
        )
        assertEquals(584_417_280L, LocalModelPreset.Gemma3OneBInt4.expectedSizeBytes)
    }

    @Test
    fun installedCatalogRowsMatchPresetsByStableArtifactIdentity() {
        val speech = LocalModelPreset.VitsChineseOnnx
        val imported = io.github.mangi.nexo.data.repository.LocalModelRecord(id = "imported-speech", displayName = "Imported",
            fileName = "directory", format = LocalModelFormat.ONNX, sizeBytes = 200, sha256 = "directory-hash",
            sourceUrl = "content://local/import", archiveSha256 = speech.expectedSha256)
        assertEquals(speech.id, LocalModelRepository.presetForRecord(imported)?.id)
        val preset = LocalModelPreset.Qwen3DynamicInt4
        val expectedHash = requireNotNull(preset.expectedSha256)
        val base = io.github.mangi.nexo.data.repository.LocalModelRecord(
            id = LocalModelRepository.downloadIdFor(preset.fallbackUrls.first()),
            displayName = "Qwen3 LiteRT",
            fileName = "${expectedHash.take(16)}-" +
                preset.url.substringAfterLast('/'),
            format = LocalModelFormat.LITERT_LM,
            sizeBytes = preset.expectedSizeBytes!!,
            sha256 = expectedHash,
            sourceUrl = preset.fallbackUrls.first(),
        )
        assertEquals(preset.id, LocalModelRepository.presetForRecord(base)?.id)
        assertEquals(
            preset.id,
            LocalModelRepository.presetForRecord(
                base.copy(sourceUrl = "content://imported/model", sha256 = expectedHash),
            )?.id,
        )
        assertEquals(
            preset.id,
            LocalModelRepository.presetForRecord(
                base.copy(
                    sourceUrl = null,
                    sha256 = "unknown",
                    fileName = "custom-${preset.url.substringAfterLast('/')}",
                ),
            )?.id,
        )
        assertNull(
            LocalModelRepository.presetForRecord(
                base.copy(sourceUrl = null, sha256 = "unknown", fileName = "unrelated.gguf"),
            ),
        )
    }

    @Test
    fun recommendedModelsUseDomesticPrimaryAndAReachableMirrorFallback() {
        assertEquals(
            "modelscope.cn",
            java.net.URI(LocalModelPreset.Qwen3DynamicInt4.url).host,
        )
        assertTrue(LocalModelPreset.Qwen3DynamicInt4.fallbackUrls.any { "hf-mirror.com" in it })
        assertTrue(LocalModelPreset.Qwen25Small.fallbackUrls.any { "hf-mirror.com" in it })
        assertTrue(LocalModelPreset.Gemma4E2B.fallbackUrls.any { "hf-mirror.com" in it })
    }

    @Test
    fun supportedExtensionsAreRecognizedCaseInsensitively() {
        mapOf(
            "model.litertlm" to LocalModelFormat.LITERT_LM,
            "model.GGUF" to LocalModelFormat.GGUF,
            "model.task" to LocalModelFormat.TASK,
            "model.onnx" to LocalModelFormat.ONNX,
            "model.tflite" to LocalModelFormat.TFLITE,
            "model.safetensors" to LocalModelFormat.SAFETENSORS,
            "model.pth" to LocalModelFormat.OTHER,
        ).forEach { (name, expected) ->
            assertEquals(expected, LocalModelFormat.fromFileName(name))
        }
        assertNull(LocalModelFormat.fromFileName("model.exe"))
    }

    @Test
    fun downloadAddressRequiresSupportedHttpArtifactWithoutCredentialsOrFragment() {
        assertEquals("https://example.com/model.zip", LocalModelRepository.validateDownloadUrl("https://example.com/model.zip"))
        assertEquals("https://example.com/model.tar.bz2", LocalModelRepository.validateDownloadUrl("https://example.com/model.tar.bz2"))
        assertEquals(
            LocalModelPreset.Gemma4E2B.url,
            LocalModelRepository.validateDownloadUrl(" ${LocalModelPreset.Gemma4E2B.url} "),
        )
        listOf(
            "ftp://example.com/model.gguf",
            "https://example.com/model.pdf",
            "https://user:secret@example.com/model.gguf",
            "https://example.com/model.gguf#fragment",
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                LocalModelRepository.validateDownloadUrl(invalid)
            }
        }
    }

    @Test
    fun localServiceEndpointAllowsLoopbackHttpAndRequiresTlsForPrivateLan() {
        listOf(
            "http://127.0.0.1:11434/v1",
            "http://localhost:1234/v1/",
            "https://192.168.1.8:8080/v1",
            "https://eta-box.local/v1",
        ).forEach { endpoint ->
            assertEquals(endpoint.trimEnd('/'), LocalModelRepository.validateServiceEndpoint(endpoint))
        }
        listOf(
            "https://api.openai.com/v1",
            "http://192.168.1.8:8080/v1",
            "http://eta-box.local/v1",
            "file:///sdcard/model.gguf",
            "http://"
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                LocalModelRepository.validateServiceEndpoint(invalid)
            }
        }
    }

    @Test
    fun android17LocalNetworkPermissionIsOnlyNeededForNonLoopbackServices() {
        assertFalse(endpointRequiresLocalNetworkPermission("http://127.0.0.1:9379/v1"))
        assertFalse(endpointRequiresLocalNetworkPermission("http://localhost:11434/v1"))
        assertTrue(endpointRequiresLocalNetworkPermission("http://192.168.1.8:8080/v1"))
        assertTrue(endpointRequiresLocalNetworkPermission("http://eta-box.local:1234/v1"))
    }

    @Test
    fun safeFileNameRemovesDirectoryTraversalAndUnsupportedCharacters() {
        assertEquals("sha-model.gguf", LocalModelFiles.safeFileName("../sha-model.gguf"))
        assertEquals("a_model.gguf", LocalModelFiles.safeFileName("a model.gguf"))
        assertEquals("b.gguf", LocalModelFiles.safeFileName("C:\\models\\b.gguf"))
    }

    @Test
    fun storageAndContextLabelsStayCompact() {
        assertEquals("0 B", formatLocalModelBytes(0))
        assertEquals("512 B", formatLocalModelBytes(512))
        assertEquals("1.0 KB", formatLocalModelBytes(1024))
        assertEquals("2.4 GB", formatLocalModelBytes(2_588_147_712L))
        assertEquals("8K", formatCompactLocalContext(8_192))
        assertEquals("32K", formatCompactLocalContext(32_768))
        assertEquals("1M", formatCompactLocalContext(1_000_000))
    }

    @Test
    fun automaticAttachmentChoosesTheMatchingServerModel() {
        assertEquals(
            "qwen2.5:0.5b",
            chooseLocalServerModelId(
                listOf("llama3:8b", "qwen2.5:0.5b"),
                "Qwen 2.5 0.5B Instruct \u00b7 GGUF",
            ),
        )
        assertEquals(
            "gemma-4-E2B-it",
            chooseLocalServerModelId(
                listOf("gemma-4-E2B-it", "llama3:8b"),
                "Gemma 4 E2B",
            ),
        )
        assertEquals(
            "first",
            chooseLocalServerModelId(listOf("first", "second"), "unknown file"),
        )
        assertEquals("", chooseLocalServerModelId(emptyList(), "anything"))
    }
}
