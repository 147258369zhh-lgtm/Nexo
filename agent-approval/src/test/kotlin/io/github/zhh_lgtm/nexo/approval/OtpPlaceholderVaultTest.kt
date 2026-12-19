package io.github.zhh_lgtm.nexo.approval

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtpPlaceholderVaultTest {
    @Test fun cleanupDuringInjectionCannotExposeTheReturnedDigits() {
        val vault = OtpPlaceholderVault()
        val first = vault.mintPlaceholder("r", "1234")
        val second = vault.mintPlaceholder("r", "123456")
        val injection = vault.resolveForKeystroke("r", "$first / $second")
        vault.clearRun("r")
        assertEquals("1234 / 123456", injection.resolvedText)
        assertEquals("[REDACTED_OTP] / [REDACTED_OTP]", injection.redactEcho(injection.resolvedText))
        assertFalse(injection.toString().contains("1234"))
        assertTrue(OtpPlaceholderVault.isSinglePlaceholder(first))
        assertFalse(OtpPlaceholderVault.isSinglePlaceholder("$first and $second"))
    }


    @Test
    fun mintResolveExpireClearAndPersistenceRedactionLifecycle() {
        var now = 1_000_000L
        val vault = OtpPlaceholderVault(clock = { now })

        // 1. Mint sequential placeholders (model never sees real digits).
        val p1 = vault.mintPlaceholder("run-1", "839204")
        val p2 = vault.mintPlaceholder("run-1", "114514")
        assertEquals("{{OTP_1}}", p1)
        assertEquals("{{OTP_2}}", p2)
        assertFalse(p1.contains("839204"))
        assertTrue(vault.containsPlaceholder("Code: $p1"))

        // 2. Keystroke resolve injects real digits right before input.
        val resolved = vault.resolveForKeystroke("run-1", p1)
        assertTrue(resolved.containedOtpPlaceholder)
        assertEquals("839204", resolved.resolvedText)
        assertEquals(1, resolved.resolvedCount)
        assertTrue(resolved.expiredPlaceholders.isEmpty())

        // Cross-run isolation: run-2 cannot resolve run-1's placeholder.
        val crossRun = vault.resolveForKeystroke("run-2", p1)
        assertEquals(listOf("{{OTP_1}}"), crossRun.expiredPlaceholders)
        assertEquals("{{OTP_1}}", crossRun.resolvedText)

        // 3. Persistence redaction removes real digits even if echoed in logs/transcript.
        val transcript = "用户输入了验证码 839204 与展示码 114514"
        val scrubbed = vault.redactForPersistence(transcript, "run-1")
        assertFalse(scrubbed.contains("839204"))
        assertFalse(scrubbed.contains("114514"))
        assertTrue(scrubbed.contains(OtpPlaceholderVault.REDACTED_OTP_TOKEN))

        // 4. TTL expiry after 5 minutes.
        now += OtpPlaceholderVault.DEFAULT_TTL_MS + 1L
        val expired = vault.resolveForKeystroke("run-1", p1)
        assertTrue(expired.containedOtpPlaceholder)
        assertEquals(0, expired.resolvedCount)
        assertEquals(listOf("{{OTP_1}}"), expired.expiredPlaceholders)
        assertEquals("{{OTP_1}}", expired.resolvedText)

        // 5. display_to_user=true registers secret for persistence scrubbing until clearRun.
        vault.registerDisplaySecret("run-display", "654321")
        val displayScrubbed = vault.redactForPersistence("你的验证码是 654321")
        assertFalse(displayScrubbed.contains("654321"))
        assertTrue(displayScrubbed.contains(OtpPlaceholderVault.REDACTED_OTP_TOKEN))

        // 6. clearRun removes all run secrets from RAM.
        val p3 = vault.mintPlaceholder("run-clear", "998877")
        assertEquals(1, vault.activePlaceholderCount("run-clear"))
        vault.clearRun("run-clear")
        assertEquals(0, vault.activePlaceholderCount("run-clear"))
        val afterClear = vault.resolveForKeystroke("run-clear", p3)
        assertEquals(listOf("{{OTP_1}}"), afterClear.expiredPlaceholders)
    }
}
