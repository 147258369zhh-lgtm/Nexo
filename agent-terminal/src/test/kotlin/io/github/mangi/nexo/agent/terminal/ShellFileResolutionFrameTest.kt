package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.workspace.files.FileToolException
import io.github.mangi.nexo.agent.device.RootCommandRevocation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ShellFileResolutionFrameTest {
    private fun backend(output: String, exit: Int = 0) = ShellFileToolBackend("android", "root", "/workspace", "/home") { _, _, _ ->
        OneShotShellResult(exit, output.toByteArray(), ByteArray(0))
    }

    @Test fun ignoresLauncherNoticeAndPreservesSpacesAndNewlinesInThePath() {
        assertEquals("/resolved/foo file\n", backend("start notice\n\u0000/resolved/foo file\n\n\u0000end notice").resolve("foo file\n"))
    }

    @Test fun refusesUnframedOrMalformedMetadataInsteadOfGuessing() {
        for (output in listOf("/looks/absolute\n", "", "\u0000relative\n\u0000", "\u0000/incomplete")) {
            val failure = assertThrows(FileToolException::class.java) { backend(output).resolve("a") }
            assertEquals("FILE_METADATA_INVALID", failure.code)
        }
    }

    @Test fun missingParentStillUsesOriginalPathWithinSelectedNamespace() {
        assertEquals("/workspace/link/../missing/new", backend("\u0000\u0000", 1).resolve("link/../missing/new"))
    }

    @Test fun preservesInFlightRevocationBeforeCheckingPermissionForTheNextFileStep() {
        var dispatched = false
        val reason = RootCommandRevocation.AFTER_DISPATCH
        val backend = ShellFileToolBackend("android", "root", "/workspace", "/home", ensureActive = {
            if (dispatched) throw FileToolException("ROOT_REVOKED", "fixture authorization lost")
        }) { _, _, _ ->
            dispatched = true
            OneShotShellResult(-3, ByteArray(0), ByteArray(0), rootRevocation = reason)
        }
        val failure = assertThrows(FileToolException::class.java) { backend.stat("/workspace/a") }
        assertEquals(reason.code, failure.code)
        assertEquals(true, failure.outcomeUnknown)
    }
}
