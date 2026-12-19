package io.github.mangi.nexo.agent.mcp.server

import android.app.Application
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LocalMcpHostTest {
    private val host = LocalMcpHost(LocalMcpService::class.java)

    @Test fun localConfirmationsExpireAndCannotBeReused() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        host.configure(app) { it.copy(notes = true) }
        host.listening("fixture")
        try {
            assertFalse(host.ask("fixture", "fixture", timeout = 1))
            assertNull(host.confirmation.value)
        } finally {
            host.stopped()
            host.configure(app) { it.copy(notes = false) }
        }
    }

    @Test fun stopDeniesPendingNoteAndStaleAnswerCannotApproveTheNextRequest() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        host.configure(app) { it.copy(notes = true) }
        host.listening("fixture")
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) { host.ask("first", "body") }
            val oldId = requireNotNull(host.confirmation.value).id
            host.stopped()
            assertFalse(first.await())
            assertNull(host.confirmation.value)
            host.listening("next")
            val next = async(start = CoroutineStart.UNDISPATCHED) { host.ask("next", "body") }
            val currentId = requireNotNull(host.confirmation.value).id
            host.answer(oldId, true)
            host.answer(currentId, false)
            assertFalse(next.await())
            assertNull(host.confirmation.value)
        } finally {
            host.stopped()
            host.configure(app) { it.copy(notes = false) }
        }
    }
}
