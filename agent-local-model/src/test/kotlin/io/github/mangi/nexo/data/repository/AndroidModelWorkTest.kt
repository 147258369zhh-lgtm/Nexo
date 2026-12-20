package io.github.mangi.nexo.data.repository

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AndroidModelWorkTest {
    @Test fun selectedMirrorStaysFirstAndOtherSourcesKeepTheirOrder() {
        val preset = LocalModelPreset(
            "model", "primary", listOf("other", "selected", "primary", "other"),
            3_000_000_000L, "digest", "license", listOf("text", "image"), listOf("audio"),
        )
        val data = modelDownloadInput(LocalModelDownloadState("id", "Fixture", sourceUrl = "selected"), preset)
        assertEquals("id", data.getString("id"))
        assertEquals("Fixture", data.getString("name"))
        assertEquals("selected", data.getString("url"))
        assertArrayEquals(arrayOf("primary", "other"), data.getStringArray("fallbackUrls"))
        assertEquals(3_000_000_000L, data.getLong("expectedSize", 0L))
        assertEquals("digest", data.getString("expectedSha"))
        assertEquals("license", data.getString("license"))
        assertEquals("text|image", data.getString("inputModalities"))
        assertEquals("audio", data.getString("outputModalities"))
    }

    @Test fun customSourceHasNoMirrorOrVerificationMetadata() {
        val data = modelDownloadInput(LocalModelDownloadState("id", sourceUrl = "custom"), null)
        assertTrue(requireNotNull(data.getStringArray("fallbackUrls")).isEmpty())
        assertEquals(0L, data.getLong("expectedSize", -1L))
        assertEquals("", data.getString("expectedSha"))
        assertEquals("", data.getString("license"))
        assertEquals("text", data.getString("inputModalities"))
        assertEquals("text", data.getString("outputModalities"))
    }
}
