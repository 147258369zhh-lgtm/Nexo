package io.github.mangi.nexo.data.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.json.JSONObject
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class AppUpdateCheckerTest {

    private val stable = """{"tag_name":"v0.1.1","assets":[{"name":"Nexo-v0.1.1.apk","size":123,"state":"uploaded","browser_download_url":"https://github.com/147258369zhh-lgtm/Nexo/releases/download/v0.1.1/Nexo-v0.1.1.apk"}]}"""

    @Test fun publicReleaseOpensItsSignedApkAsset() {
        val release = AppUpdateChecker.parseRelease(JSONObject(stable))
        assertEquals("0.1.1", release.version)
        assertEquals("https://github.com/147258369zhh-lgtm/Nexo/releases/download/v0.1.1/Nexo-v0.1.1.apk", release.url)
        assertTrue(AppUpdateChecker.isNewer(release.version, "0.1.0"))
        assertFalse(AppUpdateChecker.isNewer(release.version, "0.1.1"))
    }

    @Test fun fourSegmentReleaseUsesTheSameAssetAndChannelChecks() {
        val data = stable.replace("0.1.1", "1.0.2.4")
        val version = AppUpdateChecker.parseRelease(JSONObject(data)).version
        assertEquals("1.0.2.4", version)
        assertTrue(AppUpdateChecker.isNewer(version, "1.0.2.3"))
        assertTrue(AppUpdateChecker.isNewer(version, "1.0.2"))
        assertTrue(AppUpdateChecker.isNewer("1.0.3", version))
        assertFalse(AppUpdateChecker.isNewer(version, "1.0.2.4-debug"))
        assertFalse(AppUpdateChecker.isNewer(version, "1.0.2.10"))
        listOf("1.0", "1.0.2.4.0", "1.0.2.4-beta").forEach { invalid ->
            assertThrows(IOException::class.java) { AppUpdateChecker.parseRelease(JSONObject(data.replace(version, invalid))) }
        }
        for (field in listOf("draft", "prerelease")) {
            assertThrows(IOException::class.java) { AppUpdateChecker.parseRelease(JSONObject(data).put(field, true)) }
        }
        assertThrows(IOException::class.java) { AppUpdateChecker.parseRelease(JSONObject(data).put("assets", org.json.JSONArray())) }
    }

    @Test fun rejectsMissingOrUntrustedAssetsAndDrafts() {
        for (response in listOf(
            JSONObject(stable.replace("https://github.com/", "https://example.com/")),
            JSONObject(stable.replace("/147258369zhh-lgtm/Nexo/", "/147258369zhh-lgtm/other-repo/")),
            JSONObject(stable.replace("/download/v0.1.1/", "/download/v9.9.9/")),
            JSONObject(stable).put("draft", true),
            JSONObject(stable).put("prerelease", true),
            JSONObject(stable).put("assets", org.json.JSONArray()),
        )) assertThrows(IOException::class.java) { AppUpdateChecker.parseRelease(response) }
    }

    @Test fun updateSourceAcceptsOnlyHttpsWithoutCredentials() {
        assertTrue(AppUpdateSourceStore.normalize("https://updates.example.com/release.json").startsWith("https://"))
        assertThrows(IllegalArgumentException::class.java) { AppUpdateSourceStore.normalize("http://updates.example.com/release.json") }
        assertThrows(IllegalArgumentException::class.java) { AppUpdateSourceStore.normalize("https://u:p@updates.example.com/release.json") }
    }

    @Test
    fun newerPatchVersionIsNewer() {
        assertTrue(AppUpdateChecker.isNewer("3.0.7", "3.0.6"))
    }

    @Test
    fun sameVersionIsNotNewer() {
        assertFalse(AppUpdateChecker.isNewer("3.0.6", "3.0.6"))
    }

    @Test
    fun olderVersionIsNotNewer() {
        assertFalse(AppUpdateChecker.isNewer("3.0.5", "3.0.6"))
    }

    @Test
    fun missingSegmentsCountAsZero() {
        assertTrue(AppUpdateChecker.isNewer("3.1", "3.0.9"))
        assertFalse(AppUpdateChecker.isNewer("3.0", "3.0.1"))
    }

    @Test
    fun vPrefixIsIgnored() {
        assertTrue(AppUpdateChecker.isNewer("v3.1.0", "3.0.6"))
        assertFalse(AppUpdateChecker.isNewer("v3.0.6", "3.0.6"))
    }

    @Test
    fun debugSuffixIsIgnored() {
        assertFalse(AppUpdateChecker.isNewer("3.0.6", "3.0.6-debug"))
        assertTrue(AppUpdateChecker.isNewer("3.0.10", "3.0.9-debug"))
    }

    @Test
    fun buildMetadataIsIgnored() {
        assertFalse(AppUpdateChecker.isNewer("3.0.6", "3.0.6+a1b2c3d"))
        assertFalse(AppUpdateChecker.isNewer("3.0.6", "3.0.6-debug+a1b2c3d"))
        assertTrue(AppUpdateChecker.isNewer("3.0.7", "3.0.6+a1b2c3d"))
    }
}
