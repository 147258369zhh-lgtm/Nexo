package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.core.AgentLogger
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinuxApkAnalysisInstallerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun artifactManifestPinsOfficialHttpsDownloadsAndIntegrityMetadata() {
        val artifacts = LinuxApkAnalysisInstaller.ARTIFACTS

        assertEquals(listOf("jadx", "apktool", "smali", "baksmali"), artifacts.map { it.id })
        assertTrue(artifacts.all { artifact -> artifact.url.startsWith("https://github.com/") })
        assertTrue(artifacts.all { artifact -> artifact.preferredUrls.size == 1 })
        assertTrue(
            artifacts.all { artifact ->
                artifact.preferredUrls.single().startsWith("https://gh-proxy.com/")
            },
        )
        assertTrue(
            artifacts.all { artifact ->
                artifact.preferredUrls.all { preferred -> preferred.endsWith(artifact.url) }
            },
        )
        assertTrue(artifacts.all { artifact -> artifact.sha256.matches(Regex("[0-9a-f]{64}")) })
        assertTrue(artifacts.all { artifact -> artifact.sizeBytes > 1_000_000L })
        assertEquals(100_077_475L, artifacts.sumOf { artifact -> artifact.sizeBytes })
        assertTrue(LinuxApkAnalysisInstaller.MIN_AVAILABLE_BYTES > artifacts.sumOf { it.sizeBytes } * 2)
    }

    @Test
    fun cachedArtifactVerificationRejectsWrongSizeAndDigest() {
        val file = temporaryFolder.newFile("artifact.bin")
        val artifact = VerifiedArtifact(
            id = "fixture",
            version = "1",
            fileName = file.name,
            url = "https://example.invalid/artifact.bin",
            sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sizeBytes = 3,
        )
        val downloader = VerifiedArtifactDownloader()

        file.writeText("ab")
        assertFalse(downloader.verify(artifact, file))
        file.writeText("abd")
        assertFalse(downloader.verify(artifact, file))
        file.writeText("abc")
        assertTrue(downloader.verify(artifact, file))
    }

    @Test
    fun apktoolWrapperAutoInjectsArm64Aapt2OnBuild() {
        val wrapper = LinuxApkAnalysisInstaller.APKTOOL_WRAPPER

        assertTrue(wrapper.contains("b|build"))
        assertFalse(wrapper.contains("APKTOOL_BUILD_UNAVAILABLE"))
        assertTrue(wrapper.contains("--aapt /opt/nexo/apk-analysis/current/bin/aapt2"))
        assertTrue(wrapper.contains("exec /opt/nexo/apk-analysis/current/bin/java -jar"))
    }

    @Test
    fun aapt2ManifestAndSupportPackagesMatchArm64Requirements() {
        val arm64 = LinuxApkAnalysisInstaller.aapt2ArtifactForAbis(listOf("arm64-v8a"))
        requireNotNull(arm64)
        assertTrue(arm64.sha256.matches(Regex("[0-9a-f]{64}")))
        assertTrue(arm64.sizeBytes > 4_000_000L)
        assertTrue(linuxApkAnalysisSupportPackages(LinuxDistribution.DEBIAN).containsAll(listOf("openjdk-21-jre-headless", "zipalign", "apksigner")))
        val probe = linuxApkAnalysisProbe(
            bin = "/usr/local/bin",
            java = "/opt/nexo/apk-analysis/current/bin/java",
            versions = LinuxApkAnalysisInstaller.ARTIFACTS.associate { it.id to it.version },
        )
        assertTrue(probe.contains("aapt2"))
    }

    @Test
    fun installerChecksBothJavaLocationsAndUsesTheSelectedAbsolutePath() {
        val selector = linuxApkJavaSelection()
        assertTrue(selector.contains("'/usr/bin/java' -version"))
        assertTrue(selector.contains("'/usr/local/bin/java' -version"))
        assertTrue(selector.indexOf("'/usr/bin/java'") < selector.indexOf("'/usr/local/bin/java'"))
        assertTrue(linuxApkJavaWrapper("/usr/local/bin/java").contains("exec '/usr/local/bin/java'"))
        assertTrue(LinuxApkAnalysisInstaller.JADX_WRAPPER.contains("jadx.cli.JadxCLI"))
    }

    @Test
    fun fallbackInstallsOnlyTheDistributionHeadlessRuntime() {
        assertEquals("openjdk-21-jre-headless", linuxApkAnalysisRuntimePackage(LinuxDistribution.DEBIAN))
    }

    @Test
    fun downloaderUsesPinnedFallbackAfterOfficialEndpointFails() = runBlocking {
        val requestedHosts = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                requestedHosts += request.url.host
                if (request.url.host == "official.invalid") {
                    response(request, 502, ByteArray(0))
                } else {
                    response(request, 200, "abc".encodeToByteArray())
                }
            }
            .build()
        val artifact = VerifiedArtifact(
            id = "fixture",
            version = "1",
            fileName = "fixture.bin",
            url = "https://official.invalid/fixture.bin",
            sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sizeBytes = 3,
            fallbackUrls = listOf("https://fallback.invalid/fixture.bin"),
        )
        val target = File(temporaryFolder.root, artifact.fileName)
        val events = mutableListOf<String>()
        assertTrue(VerifiedArtifactDownloader(client, NoopLogger).download(artifact, target,
            onVerifying = { events += "checksum" },
            onProgress = { done, total -> events += "download:$done/$total" }))
        assertEquals(listOf("official.invalid", "fallback.invalid"), requestedHosts)
        assertEquals("abc", target.readText())
        assertEquals(listOf("download:3/3", "checksum"), events)
    }

    @Test
    fun downloaderUsesPreferredMirrorBeforeOfficialEndpoint() = runBlocking {
        val requestedHosts = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                requestedHosts += request.url.host
                response(request, 200, "abc".encodeToByteArray())
            }
            .build()
        val artifact = VerifiedArtifact(
            id = "fixture",
            version = "1",
            fileName = "preferred-fixture.bin",
            url = "https://official.invalid/fixture.bin",
            sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sizeBytes = 3,
            preferredUrls = listOf("https://mirror.invalid/fixture.bin"),
        )
        val target = File(temporaryFolder.root, artifact.fileName)

        assertTrue(VerifiedArtifactDownloader(client, NoopLogger).download(artifact, target))
        assertEquals(listOf("mirror.invalid"), requestedHosts)
    }

    private fun response(request: Request, code: Int, body: ByteArray): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Failed")
            .body(body.toResponseBody())
            .build()

    private object NoopLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
