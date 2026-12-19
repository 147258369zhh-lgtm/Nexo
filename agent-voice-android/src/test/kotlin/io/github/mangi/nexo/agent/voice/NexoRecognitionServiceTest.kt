package io.github.mangi.nexo.agent.voice

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.RemoteException
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33, 37],
    application = Application::class,
    shadows = [NexoRecognitionServiceTest.Recognizer::class, NexoRecognitionServiceTest.Client::class],
)
@LooperMode(LooperMode.Mode.PAUSED)
class NexoRecognitionServiceTest {
    class TestService : NexoRecognitionService() {
        fun start(client: Callback, intent: Intent = Intent()) = onStartListening(intent, client)
        fun stop(client: Callback) = onStopListening(client)
        fun cancel(client: Callback) = onCancel(client)
    }

    private val controller = Robolectric.buildService(TestService::class.java).create()
    private val service = controller.get()
    private val main = shadowOf(Looper.getMainLooper())
    private val callback = ReflectionHelpers.callConstructor(RecognitionService.Callback::class.java)
    private val client = Shadow.extract<Client>(callback)
    private var destroyed = false

    @Before fun setUp() {
        Recognizer.created.clear()
        Recognizer.failStart = false
    }

    @After fun tearDown() {
        if (!destroyed) controller.destroy()
        main.idle()
        Recognizer.created.clear()
    }

    private fun start(): Recognizer {
        val intent = Intent("test.recognize")
        service.start(callback, intent)
        main.idle()
        return Recognizer.created.last().also { assertSame(intent, it.started) }
    }

    @Test fun destroyDiscardsPendingStartAndRejectsLaterStarts() {
        service.start(callback)
        assertTrue(Recognizer.created.isEmpty())
        controller.destroy()
        destroyed = true
        service.start(callback)
        main.idle()
        assertTrue(Recognizer.created.isEmpty())
        assertTrue(client.events.isEmpty())
    }

    @Test fun oldListenerCannotForwardOrFinishReplacementWithSameCallback() {
        val first = start()
        val stale = checkNotNull(first.listener)
        val second = start()
        assertEquals(1, first.destroys)
        stale.onPartialResults(Bundle())
        stale.onResults(Bundle())
        stale.onError(SpeechRecognizer.ERROR_NETWORK)
        assertTrue(client.events.isEmpty())
        assertEquals(0, second.destroys)
        val current = checkNotNull(second.listener)
        current.onPartialResults(Bundle())
        service.stop(callback)
        main.idle()
        assertEquals(1, second.stops)
        assertEquals(0, second.destroys)
        current.onResults(Bundle())
        current.onError(SpeechRecognizer.ERROR_NETWORK)
        assertEquals(listOf("partial", "result"), client.events)
        assertEquals(1, second.destroys)
    }

    @Test fun failedStopReportsErrorAndReleasesEvenWhenDetachAndErrorDeliveryFail() {
        val delegate = start()
        val stale = checkNotNull(delegate.listener)
        delegate.failStop = true
        delegate.failDetach = true
        client.disconnected = true
        service.stop(callback)
        main.idle()
        stale.onResults(Bundle())
        assertEquals(listOf("error-${SpeechRecognizer.ERROR_CLIENT}"), client.events)
        assertEquals(1, delegate.destroys)
        client.disconnected = false
        checkNotNull(start().listener).onResults(Bundle())
        assertEquals(listOf("error-${SpeechRecognizer.ERROR_CLIENT}", "result"), client.events)
    }

    @Test fun cancelInvalidatesListenerBeforeCallingDelegate() {
        val delegate = start()
        val stale = checkNotNull(delegate.listener)
        service.cancel(callback)
        main.idle()
        stale.onPartialResults(Bundle())
        assertTrue(client.events.isEmpty())
        assertEquals(1, delegate.cancels)
        assertEquals(1, delegate.destroys)
    }

    @Test fun startFailureReportsClientErrorAndDestroysDelegate() {
        Recognizer.failStart = true
        val delegate = start()
        assertEquals(listOf("error-${SpeechRecognizer.ERROR_CLIENT}"), client.events)
        assertEquals(1, delegate.destroys)
    }

    @Test fun destroyReleasesActiveDelegateAndSuppressesLateResults() {
        val delegate = start()
        val stale = checkNotNull(delegate.listener)
        controller.destroy()
        destroyed = true
        stale.onResults(Bundle())
        assertTrue(client.events.isEmpty())
        assertEquals(1, delegate.destroys)
    }

    @Implements(RecognitionService.Callback::class)
    class Client {
        val events = mutableListOf<String>()
        var disconnected = false

        @Implementation fun partialResults(results: Bundle) {
            events.add("partial")
        }

        @Implementation fun results(results: Bundle) {
            events.add("result")
        }

        @Implementation fun error(code: Int) {
            events.add("error-$code")
            if (disconnected) throw RemoteException()
        }
    }

    @Implements(SpeechRecognizer::class)
    class Recognizer {
        var listener: RecognitionListener? = null
        var started: Intent? = null
        var failStop = false
        var failDetach = false
        var stops = 0
        var cancels = 0
        var destroys = 0

        @Implementation fun setRecognitionListener(value: RecognitionListener?) {
            check(value != null || !failDetach)
            listener = value
        }

        @Implementation fun startListening(intent: Intent) {
            started = intent
            check(!failStart)
        }

        @Implementation fun stopListening() {
            stops++
            check(!failStop)
        }

        @Implementation fun cancel() {
            cancels++
            listener?.onError(SpeechRecognizer.ERROR_CLIENT)
        }

        @Implementation fun destroy() {
            destroys++
        }

        companion object {
            val created = mutableListOf<Recognizer>()
            var failStart = false

            @JvmStatic @Implementation
            fun isOnDeviceRecognitionAvailable(context: Context): Boolean = true

            @JvmStatic @Implementation
            fun createOnDeviceSpeechRecognizer(context: Context): SpeechRecognizer =
                ReflectionHelpers.callConstructor(SpeechRecognizer::class.java).also {
                    created.add(Shadow.extract<Recognizer>(it))
                }
        }
    }
}
