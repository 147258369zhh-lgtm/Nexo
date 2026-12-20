package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.accessibility.PackageWindowVisibility
import io.github.mangi.nexo.core.AgentLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class EntrySurfaceGuardTest {
    private val applicationId = "example.test.nexo"

    @Test
    fun disabledHandoffDoesNotCreateGuard() {
        val guard = EntrySurfaceGuard.from(
            handoff = handoff(source = "breeno", dismiss = false),
            logger = NoOpLogger,
            applicationId = applicationId,
            client = { error("unexpected accessibility call") },
        )

        assertNull(guard)
    }

    @Test
    fun breenoGuardKeepsExclusionUntilTheFirstScreenshotConsumesIt() {
        val guard = EntrySurfaceGuard.from(
            handoff = handoff(source = "breeno", dismiss = true),
            logger = NoOpLogger,
            applicationId = applicationId,
            client = { error("unexpected accessibility call") },
        )

        assertNotNull(guard)
        assertEquals("com.heytap.speechassist", guard?.targetPackageName)
        assertEquals(setOf("com.heytap.speechassist"), guard?.consumeScreenshotExcludedPackages())
        assertTrue(guard?.consumeScreenshotExcludedPackages().orEmpty().isEmpty())
    }

    @Test
    fun xiaoAiGuardUsesOnlyTheXiaoAiPackage() {
        val guard = EntrySurfaceGuard.from(
            handoff = handoff(source = "xiaoai", dismiss = true),
            logger = NoOpLogger,
            applicationId = applicationId,
            client = { error("unexpected accessibility call") },
        )

        assertNotNull(guard)
        assertEquals("com.miui.voiceassist", guard?.targetPackageName)
        assertEquals(setOf("com.miui.voiceassist"), guard?.consumeScreenshotExcludedPackages())
    }

    @Test
    fun nexoVoiceGuardExcludesNexoUntilTheVoiceWindowIsDismissed() {
        val dismissCalls = AtomicInteger()
        val guard = EntrySurfaceGuard.from(
            handoff = handoff(
                source = AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE,
                dismiss = true,
            ),
            logger = NoOpLogger,
            applicationId = applicationId,
            client = { error("unexpected accessibility call") },
            nexoVoiceSurfaceDismissal = {
                dismissCalls.incrementAndGet()
                true
            },
        )

        assertNotNull(guard)
        assertEquals(applicationId, guard?.targetPackageName)
        assertTrue(guard?.dismissOnce() == true)
        assertTrue(guard?.dismissOnce() == true)
        assertEquals(1, dismissCalls.get())
        assertEquals(setOf(applicationId), guard?.consumeScreenshotExcludedPackages())
    }

    @Test
    fun nexoVoiceOwnedDismissalCanRetryWithoutSendingBackToTheUnderlyingApp() {
        val dismissCalls = AtomicInteger()
        val guard = EntrySurfaceGuard.from(
            handoff = handoff(
                source = AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE,
                dismiss = true,
            ),
            logger = NoOpLogger,
            applicationId = applicationId,
            client = { error("unexpected accessibility call") },
            nexoVoiceSurfaceDismissal = {
                dismissCalls.incrementAndGet() >= 2
            },
        )

        assertFalse(guard?.dismissOnce() == true)
        assertTrue(guard?.dismissOnce() == true)
        assertEquals(2, dismissCalls.get())
    }

    @Test
    fun unknownEntryStillCreatesDismissGuardWithoutGuessingAPackage() {
        val guard = EntrySurfaceGuard.from(
            handoff = handoff(source = "future_entry", dismiss = true),
            logger = NoOpLogger,
            applicationId = applicationId,
            client = { error("unexpected accessibility call") },
        )

        assertNotNull(guard)
        assertNull(guard?.targetPackageName)
        assertTrue(guard?.consumeScreenshotExcludedPackages().orEmpty().isEmpty())
    }

    @Test
    fun knownEntryAlreadyGoneMustNotSendBackIntoUnderlyingApp() {
        assertEquals(
            EntrySurfaceDismissPolicy.Decision.ALREADY_GONE,
            EntrySurfaceDismissPolicy.decide(
                targetPackageName = "com.heytap.speechassist",
                visibility = PackageWindowVisibility.GONE,
            ),
        )
        assertEquals(
            EntrySurfaceDismissPolicy.Decision.SEND_BACK,
            EntrySurfaceDismissPolicy.decide(
                targetPackageName = "com.heytap.speechassist",
                visibility = PackageWindowVisibility.VISIBLE,
            ),
        )
        assertEquals(
            EntrySurfaceDismissPolicy.Decision.SEND_BACK,
            EntrySurfaceDismissPolicy.decide(
                targetPackageName = null,
                visibility = null,
            ),
        )
    }

    @Test
    fun unknownVisibilityDefersWithoutClearingScreenshotExclusion() {
        assertEquals(
            EntrySurfaceDismissPolicy.Decision.DEFER,
            EntrySurfaceDismissPolicy.decide(
                targetPackageName = "com.heytap.speechassist",
                visibility = PackageWindowVisibility.UNKNOWN,
            ),
        )
    }

    @Test
    fun missingClientIsLookedUpAgainWithoutLosingScreenshotExclusion() {
        var lookups = 0
        val guard = requireNotNull(EntrySurfaceGuard.from(
            handoff("breeno", true), NoOpLogger, applicationId,
            client = { lookups++; null },
        ))
        assertEquals(0, lookups)
        assertFalse(guard.dismissOnce())
        assertFalse(guard.dismissOnce())
        assertEquals(2, lookups)
        assertEquals(setOf("com.heytap.speechassist"), guard.consumeScreenshotExcludedPackages())
    }

    private fun handoff(source: String, dismiss: Boolean) =
        AgentRuntimeWire.EntryHandoff(
            id = "run-1",
            source = source,
            payload = "{}",
            dismissEntrySurfaceOnForegroundOperation = dismiss,
        )

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
