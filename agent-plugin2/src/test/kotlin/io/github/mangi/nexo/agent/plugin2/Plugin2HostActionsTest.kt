package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import java.security.KeyStoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2HostActionsTest {
    private val manifest = Plugin2ManifestParser.parse(
        """{"manifestVersion":1,"id":"fixture.host","name":"Host","version":"1.0.0",
           "contributes":{"configPage":"index.html"}}""",
    )
    private val record = Plugin2Record(
        manifest.id, manifest.version, true, true, "dev", "", "", 1L, 1L, manifest = manifest,
    )
    private val store by lazy {
        val app = RuntimeEnvironment.getApplication()
        Plugin2Store(
            app,
            syncProvider = { _, _ -> error("Unexpected provider change") },
            secretStore = Plugin2SecretStore(app) { throw KeyStoreException("locked") },
        )
    }
    private val log = Plugin2RuntimeLog()
    private val results = mutableListOf<Pair<String, Any?>>()
    private val toasts = mutableListOf<String>()

    private suspend fun execute(
        method: String,
        params: JSONObject = JSONObject(),
        authorize: suspend () -> Unit = { error("Unexpected file authorization") },
    ) = executePlugin2HostAction(
        store, record, method, params, authorize, log::appendLog,
        setUiResult = { id, value -> results.add(id to value) },
        showToast = { toasts.add(it) },
    )

    @Test fun fileAuthorizationPrecedesParameterParsingAndPropagatesCancellation() = runBlocking {
        for (method in listOf("fs.read", "fs.write", "fs.exists", "fs.list", "fs.delete")) {
            val denied = Plugin2InvocationDenied("denied")
            val failure = runCatching { execute(method) { throw denied } }.exceptionOrNull()
            assertSame(denied, failure)
        }
        val cancelled = CancellationException("revoked")
        val params = JSONObject().put("uri", "data://proof").put("content", "unexpected")
        assertSame(cancelled, runCatching { execute("fs.write", params) { throw cancelled } }.exceptionOrNull())
        assertFalse(store.resolveDataUri(record.id, "data://proof").exists())
    }

    @Test fun authorizedFilesRoundTripAndRejectOversizedUtf8BeforeOverwrite() = runBlocking {
        var grants = 0
        val params = JSONObject().put("uri", "data://proof").put("content", "原文")
        assertTrue(execute("fs.write", params) { grants++ }.getJSONObject("result").getBoolean("written"))
        params.put("content", "界".repeat(1_400_000))
        val error = runCatching { execute("fs.write", params) { grants++ } }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals("原文", execute("fs.read", params) { grants++ }.getJSONObject("result").getString("content"))
        assertTrue(execute("fs.delete", params) { grants++ }.getBoolean("result"))
        assertEquals(4, grants)
    }

    @Test fun malformedAndUnavailableSecretsKeepDistinctErrors() = runBlocking {
        val params = JSONObject().put("key", "token").put("value", false)
        val malformed = execute("secrets.set", params)
        assertFalse(malformed.getBoolean("ok"))
        assertEquals("PLUGIN2_SECRET_VALUE_REQUIRED", malformed.getString("error"))
        val locked = execute("secrets.set", params.put("value", "fixture"))
        assertFalse(locked.getBoolean("ok"))
        assertEquals("PLUGIN2_SECRET_UNAVAILABLE", locked.getString("error"))
        assertFalse(locked.has("result"))
        assertEquals("", execute("secrets.get", params).getString("result"))
    }

    @Test fun callbacksAndUnsupportedMethodsKeepHostResponseShape() = runBlocking {
        val params = JSONObject().put("level", " warning ").put("message", " text ")
        assertTrue(execute("log", params).isNull("result"))
        val entry = log.logsFor(record.id).single()
        assertEquals("WARNING", entry.level)
        assertEquals(" text ", entry.message)
        execute("ui.toast", params)
        execute("ui.toast", JSONObject().put("message", " "))
        assertEquals(listOf("text"), toasts)
        assertTrue(execute("ui.setResult").getJSONObject("result").getBoolean("stored"))
        assertEquals(record.id, results.single().first)
        assertSame(JSONObject.NULL, results.single().second)
        assertEquals("UNSUPPORTED_HOST_METHOD:fs.unknown", execute("fs.unknown").getString("error"))
    }
}
