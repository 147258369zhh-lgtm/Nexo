package io.github.mangi.nexo.agent.terminal

import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeEnvironmentTest {
    @Test fun gitTokensNeverEnterPublicEnvironmentOrLauncherArguments() {
        val secret = "synthetic-credential-42"
        val bridge = BridgeEnvironment(mapOf("GH_TOKEN" to secret, "NEXO_GIT_TOKEN" to secret))
        assertTrue(bridge.publicValues.isEmpty())
        assertTrue(bridge.required)
        assertFalse(bridge.wrap("launcher").contains(secret))
        assertFalse(bridge.guest().any { it.contains(secret) })
    }

    @Test fun privatePipeSurvivesCleanEnvironmentAndRestoresStdin() {
        val values = linkedMapOf(
            "NEXO_CLI_TOKEN" to " test'\\$ 1 ",
            "NEXO_OPENAI_API_KEY" to "probe\" \\token",
            "NEXO_ADB_BRIDGE_TOKEN" to "sample *test* ",
        )
        val bridge = BridgeEnvironment(values + ("LANG" to "C"))
        assertEquals(mapOf("LANG" to "C"), bridge.publicValues)
        val check = "IFS= read -r original || exit 92; " +
            "printf '%s\\n' \"\$NEXO_CLI_TOKEN\" \"\$NEXO_OPENAI_API_KEY\" \"\$NEXO_ADB_BRIDGE_TOKEN\" \"\$original\""
        val guest = bridge.guest() + listOf("/bin/sh", "-c", check)
        val script = bridge.wrap("env -i " + guest.joinToString(" ", transform = ::shellQuote))
        values.values.forEach { assertFalse(script.contains(it)) }
        // Java's Windows argv encoder and MSYS disagree on nested double quotes.
        // Keep the launcher byte-identical to the Android script under test.
        val file = java.io.File.createTempFile("nexo-env-", ".sh")
        file.writeText(script)
        val process = ProcessBuilder("sh", file.absolutePath.replace('\\', '/')).apply {
            bridge.inject(this)
            redirectErrorStream(true)
        }.start()
        try {
            process.outputStream.use { it.write("stdin\n".toByteArray()) }
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            val lines = process.inputStream.bufferedReader().readLines()
            assertEquals(lines.toString(), 0, process.exitValue())
            assertEquals(values.values.toList() + "stdin", lines)
        } finally {
            process.destroy()
            file.delete()
        }
    }
}
