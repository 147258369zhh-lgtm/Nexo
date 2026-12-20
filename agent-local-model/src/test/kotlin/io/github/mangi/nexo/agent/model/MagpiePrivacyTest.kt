package io.github.mangi.nexo.agent.model

import android.app.Application
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MagpiePrivacyTest {
    @Test fun enablingPrivacyRestartsDaemonOnlyOnTransition() {
        val context = RuntimeEnvironment.getApplication()
        var restarts = 0
        val update: (() -> Boolean) -> Unit = { change -> if (change()) restarts++ }
        try {
            MagpiePrivacy.setEnabled(context, false, update)
            MagpiePrivacy.setEnabled(context, true, update)
            MagpiePrivacy.setEnabled(context, true, update)
            MagpiePrivacy.setEnabled(context, false, update)
            assertEquals(1, restarts)
            MagpiePrivacy.setEnabled(context, true, update)
            assertEquals(2, restarts)
        } finally {
            MagpiePrivacy.setEnabled(context, false)
        }
    }
    @Test fun apiProcessOnlyLoadsTheRedactionKeyWhenRequested() {
        val context = RuntimeEnvironment.getApplication()
        var calls = 0
        fun start() = MagpiePrivacy.startupKeyIfEnabled(context) { calls++; "test-key" }
        assertEquals(null, start())
        assertEquals(0, calls)
        try {
            MagpiePrivacy.setEnabled(context, true)
            assertEquals("test-key", start())
        } finally {
            MagpiePrivacy.setEnabled(context, false)
        }
        assertEquals(null, start())
        assertEquals(1, calls)
    }

    @Test fun aLiveClientReadsTheSwitchAndNeverTrustsCallerHeaders() {
        val context = RuntimeEnvironment.getApplication()
        EmbeddedMagpieDaemon.initialize(context)
        val header = "X-Nexo-Redact-Secrets"
        val received = mutableListOf<List<String>>()
        val client = OkHttpClient.Builder()
            .addInterceptor(MagpiePrivacy.interceptor)
            .addInterceptor { chain ->
                received += chain.request().headers(header)
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body("{}".toResponseBody()).build()
            }.build()
        fun send(post: Boolean = true) {
            val request = Request.Builder().url("http://127.0.0.1/v1/chat/completions")
                .addHeader(header, "1").addHeader(header, "untrusted")
                .apply { if (post) this.post("{}".toRequestBody()) }.build()
            client.newCall(request).execute().use { assertEquals(200, it.code) }
        }
        assertFalse(MagpiePrivacy.enabled(context))
        send()
        try {
            MagpiePrivacy.setEnabled(context, true)
            send()
            send(post = false)
        } finally {
            MagpiePrivacy.setEnabled(context, false)
        }
        send()
        assertEquals(listOf(emptyList(), listOf("1"), emptyList(), emptyList()), received)
    }
}
