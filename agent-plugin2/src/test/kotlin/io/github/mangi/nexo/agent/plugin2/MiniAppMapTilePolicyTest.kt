package io.github.mangi.nexo.agent.plugin2

import java.net.URI
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniAppMapTilePolicyTest {
    private val manifest = Plugin2ManifestParser.parse(
        """{"manifestVersion":1,"id":"fixture.maps","name":"Map","version":"1.0.0",
           "contributes":{"configPage":"index.html"}}""",
    ).copy(network = Plugin2NetworkDeclaration(listOf("tile.openstreetmap.org")))
    private val record = Plugin2Record(
        manifest.id, manifest.version, true, true, "dev", "", "", 1L, 1L, manifest = manifest,
    )
    private val location = MiniAppLocationSnapshot(32.125, 115.125, 1f, "mock", 1L, 32.375, 115.375)
    private val url = "https://tile.openstreetmap.org/10/12/34.png"

    private fun allowed(target: String = url, method: String = "GET", params: JSONObject = JSONObject()) =
        MiniAppMapTilePolicy.isBenignMapTileGet(record, URI(target), method, params, location)

    @Test fun onlyDeclaredReadsWithoutBodyQualify() {
        assertTrue(allowed())
        assertTrue(allowed(method = "HEAD"))
        assertFalse(allowed(url.replace("openstreetmap.org", "opentopomap.org")))
        assertFalse(allowed(method = "POST"))
        assertFalse(allowed(params = JSONObject().put("body", "data")))
    }

    @Test fun locationQueryOrCoordinateInHeadersDisqualifiesTile() {
        assertFalse(allowed(url + "?lat=1"))
        assertFalse(allowed(url + "?value=32.125"))
        assertFalse(allowed(params = JSONObject().put("headers", JSONObject().put("X-Value", "115.375"))))
    }
}
