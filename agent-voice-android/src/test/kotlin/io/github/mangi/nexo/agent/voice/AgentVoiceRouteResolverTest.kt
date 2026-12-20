package io.github.mangi.nexo.agent.voice

import android.app.Application
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentVoiceRouteResolverTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val cloud = SpeechSettings(tts = TtsProvider.QWEN)

    @Test
    fun disabledAndUnconfiguredLocalRoutesNeverReadCredentials() = runBlocking {
        val route = AgentVoiceRouteResolver(
            readSettings = { throw AssertionError("Expected the chat settings snapshot") },
            readCredentials = { throw AssertionError("Unexpected credential read") },
            resolveCredentials = { _, _, _ -> throw AssertionError("Unexpected credential resolution") },
            invocationContext = { EmptyCoroutineContext },
        )
        for (provider in listOf(TtsProvider.NONE, TtsProvider.LOCAL)) {
            val snapshot = SpeechSettings(tts = provider)
            assertNull(route.load(context, settingsProvider = { snapshot }))
        }
    }

    @Test
    fun preflightCapturesInvocationAtCallTimeAndValidatesResolvedCredentials() {
        val invocation = CoroutineName("voice-preflight")
        var captures = 0
        val stored = SpeechCredentials()
        val route = AgentVoiceRouteResolver(
            readSettings = {
                assertSame(invocation, currentCoroutineContext()[CoroutineName])
                cloud
            },
            readCredentials = { stored },
            resolveCredentials = { _, settings, credentials ->
                assertSame(cloud, settings)
                assertSame(stored, credentials)
                SpeechCredentials(qwenTts = "test-key")
            },
            invocationContext = {
                captures++
                invocation
            },
        )
        assertEquals(0, captures)
        assertTrue(route.isAvailable(context))
        assertEquals(1, captures)
    }

    @Test
    fun cloudReadFailureAndInvalidResolvedCredentialsDoNotFallBack() = runBlocking {
        val route = AgentVoiceRouteResolver(
            readSettings = { cloud },
            readCredentials = { error("unreadable") },
            resolveCredentials = { _, _, _ -> SpeechCredentials() },
            invocationContext = { EmptyCoroutineContext },
        )
        assertFalse(route.isAvailable(context))
        assertNull(route.load(context, credentialsProvider = { SpeechCredentials(qwenTts = "stored") }))
    }

    @Test
    fun bothCancellationSignalsEscapeCredentialResolution() {
        for (signal in listOf(CancellationException("stopped"), AgentRunCancelledException())) {
            val route = AgentVoiceRouteResolver(
                readSettings = { cloud },
                readCredentials = { SpeechCredentials() },
                resolveCredentials = { _, _, _ -> throw signal },
                invocationContext = { EmptyCoroutineContext },
            )
            val thrown = assertThrows(Exception::class.java) {
                runBlocking { route.load(context) }
            }
            assertSame(signal, thrown)
        }
    }
}
