package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.approval.pluginBridgeAudit
import android.app.Application
import io.github.mangi.nexo.agent.web.WebHttpResponse
import java.io.File
import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2HttpsResourceTest {
    @get:Rule val temp = TemporaryFolder()

    @org.junit.Before fun initSettings() {
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(RuntimeEnvironment.getApplication())
    }

    @Test fun admissionIsBoundToOneResourceAndAuditedWithoutItsPath() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val manager = Plugin2RuntimeManager.get(context)
        val record = install(manager.store)
        var calls = 0
        val broker = MiniAppCapabilityBroker(context, manager.store, manager.storageEngine, manager.permissionStore,
            fetchResource = { url ->
                assertEquals(URL, url.toString())
                calls++
                fixture()
            },
        )
        val request = JSONObject().put("url", URL)
        assertDenied("PLUGIN2_RESOURCE_APPROVAL_REQUIRED") { broker.dispatch(record.id, METHOD, request, record) }
        assertDenied("PLUGIN2_RESOURCE_APPROVAL_REQUIRED") { manager.invokeHostBridge(record.id, METHOD, request, record) }
        assertEquals(0, calls)

        lateinit var approvalId: String
        val result = broker.dispatch(record.id, METHOD, request, record, approveResource = {
            assertEquals(record.id, it.requesterId)
            assertEquals(record.version, it.version)
            assertEquals(URL, it.url)
            approvalId = it.id
            true
        })
        assertEquals(1, calls)
        assertEquals("image/png", result.getString("mimeType"))
        assertEquals(PNG, result.getString("base64"))
        assertDenied("PLUGIN2_RESOURCE_APPROVAL_REQUIRED") { broker.dispatch(record.id, METHOD, request, record) }
        assertEquals(1, calls)

        val rows = pluginBridgeAudit(context).records().filter { it.optString("request_id") == approvalId }
        assertEquals(listOf("admitted", "result_ready"), rows.map { it.getString("stage") })
        assertTrue(rows.all { it.getString("host") == "tiles.fixture.test" && it.getString("destination_digest").length == 64 })
        assertFalse(rows.any { it.toString().contains("/tiles/") || it.toString().contains(PNG) })
    }

    @Test fun installationIsRecheckedBeforeNetworkAndBeforeResultRelease() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val manager = Plugin2RuntimeManager.get(context)
        val record = install(manager.store)
        var calls = 0
        val broker = MiniAppCapabilityBroker(context, manager.store, manager.storageEngine, manager.permissionStore,
            fetchResource = {
                calls++
                manager.store.setSafeMode(true)
                fixture()
            },
        )
        val request = JSONObject().put("url", URL)
        assertDenied("PLUGIN2_SAFE_MODE") {
            broker.dispatch(record.id, METHOD, request, record, approveResource = {
                manager.store.setSafeMode(true)
                true
            })
        }
        assertEquals(0, calls)
        manager.store.setSafeMode(false)
        assertDenied("PLUGIN2_SAFE_MODE") {
            broker.dispatch(record.id, METHOD, request, record, approveResource = { true })
        }
        assertEquals(1, calls)
        val records = pluginBridgeAudit(context).records()
            .filter { it.optString("reason") == "PLUGIN2_SAFE_MODE" }
        assertEquals(listOf("denied", "result_withheld"), records.map { it.getString("stage") })
    }

    @Test fun transportAcceptsOnlyPublicHttpsImagesWithinTheResponseLimit() {
        for (url in listOf("http://tiles.fixture.test/tile.png", "https://tiles.fixture.test:8443/tile.png",
            "https://user:password@tiles.fixture.test/tile.png", "https://tiles.fixture.test/tile.png?token=x",
            "https://localhost/tile.png")) {
            assertEquals("PLUGIN2_RESOURCE_URL_DENIED", assertThrows(Plugin2InvocationDenied::class.java) {
                Plugin2ResourceValidation.validate(url)
            }.code)
        }
        val public = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        assertEquals(listOf(public), Plugin2ResourceValidation.requirePublicAddresses(listOf(public)))
        assertThrows(UnknownHostException::class.java) {
            Plugin2ResourceValidation.requirePublicAddresses(listOf(public, InetAddress.getLoopbackAddress()))
        }
        assertEquals("image/png", Plugin2ResourceValidation.checkedMimeType(fixture()))
        for ((response, code) in listOf(
            fixture().copy(status = 302) to "PLUGIN2_RESOURCE_REDIRECT_DENIED",
            fixture().copy(status = 403) to "PLUGIN2_RESOURCE_HTTP_ERROR",
            fixture().copy(truncated = true) to "PLUGIN2_RESOURCE_TOO_LARGE",
            fixture().copy(contentType = "text/html") to "PLUGIN2_RESOURCE_TYPE_DENIED",
            fixture().copy(bytes = "<html>Fixture</html>".toByteArray()) to "PLUGIN2_RESOURCE_TYPE_DENIED",
        )) {
            assertEquals(code, assertThrows(Plugin2InvocationDenied::class.java) {
                Plugin2ResourceValidation.checkedMimeType(response)
            }.code)
        }
    }

    private fun fixture() = WebHttpResponse(URL, URL, 200, "image/png", java.util.Base64.getDecoder().decode(PNG), false)

    private suspend fun assertDenied(code: String, call: suspend () -> Any) {
        assertEquals(code, (runCatching { call() }.exceptionOrNull() as? Plugin2InvocationDenied)?.code)
    }

    private suspend fun install(store: Plugin2Store): Plugin2Record {
        val source = temp.newFolder()
        File(source, "index.html").writeText("<!doctype html><title>Resource fixture</title>")
        File(source, "plugin.json").writeText(
            """{"manifestVersion":1,"id":"fixture.https-resource","name":"Fixture","version":"1.0.0",
                "miniApp":{"entry":"index.html","permissions":[]},"contributes":{}}""",
        )
        return store.recordPrivilegedApproval(store.installFromDirectory(source), true)
    }

    private companion object {
        const val METHOD = "network.getResource"
        const val URL = "https://tiles.fixture.test/tiles/1/1/1.png"
        const val PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aG1sAAAAASUVORK5CYII="
    }
}
