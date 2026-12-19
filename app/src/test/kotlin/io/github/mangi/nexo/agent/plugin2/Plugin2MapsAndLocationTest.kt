package io.github.mangi.nexo.agent.plugin2

import android.Manifest
import android.app.Application
import android.content.ActivityNotFoundException
import android.util.Base64
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.web.WebHttpResponse
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.ui.screens.plugin2.Plugin2ForgePromptBuilder
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PluginAuditSeverity
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2MapsAndLocationTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun initSettings() {
        SettingsDataStore.init(app)
        runBlocking { AgentPermissionPolicy.setMode(AgentPermissionMode.SMART_APPROVAL) }
    }

    @Test
    fun locationPermissionParsingForegroundGrantAndRl4TaintWorkEndToEnd() = runBlocking {
        assertTrue(MiniAppPermissions.LOCATION in MiniAppPermissions.ALL)
        assertTrue(MiniAppPermissions.LOCATION in MiniAppPermissions.EXPLICIT_CONSENT_REQUIRED)
        assertEquals("获取设备定位", MiniAppPermissions.labelFor(MiniAppPermissions.LOCATION))

        val dir = temp.newFolder("geo_map_app")
        File(dir, "pages/index.html").apply {
            parentFile?.mkdirs()
            writeText("""<!doctype html><link rel="stylesheet" href="/__nexo/nexo-map.css"/><script src="/__nexo/nexo.js"></script><script src="/__nexo/nexo-map.js"></script><div id="map"></div>""")
        }
        File(dir, "plugin.json").writeText(
            """{"manifestVersion":1,"id":"dev.geo_demo","name":"Geo Demo","version":"1.0.0","appType":"mini_app","network":{"allowedDomains":["*.is.autonavi.com","api.geo.example"]},"miniApp":{"entry":"pages/index.html","permissions":["storage","location","network.fetch"]},"contributes":{}}""",
        )

        val validation = Plugin2Validator.validateDirectory(dir)
        assertTrue("Expected valid manifest: ${validation.errors}", validation.ok)
        assertTrue("Expected zero warnings for self-hosted nexo-map assets: ${validation.warnings}", validation.warnings.isEmpty())

        val audit = Plugin2SecurityAuditor.auditDirectory(dir, sourceKind = "zip")
        assertTrue(
            audit.findings.any {
                it.code == Plugin2SecurityAuditor.CODE_ELEVATED_CAPABILITY &&
                    it.severity == PluginAuditSeverity.WARN &&
                    it.summary.contains("location")
            },
        )

        val store = Plugin2Store(app)
        val storage = MiniAppStorageEngine(temp.newFolder("geo_storage"))
        val perms = MiniAppPermissionStore(app)
        val rec = store.recordPrivilegedApproval(store.installFromDirectory(dir, sourceKind = "zip"), true)

        val broker = MiniAppCapabilityBroker(
            appContext = app,
            store = store,
            storage = storage,
            permissions = perms,
            fetchNetwork = { _, url, _, _, _ -> JSONObject().put("ok", true).put("status", 200).put("url", url) },
            locationProvider = MiniAppLocationProvider(app) { _, _ ->
                MiniAppLocationProvider.fromCoordinates(39.9087, 116.3975, accuracyMeters = 12.5f, provider = "fused", timestampMs = 1_700_000_000_000L)
            },
        )

        // 1. Denied before explicit MiniApp location grant
        val noGrantErr = runCatching { broker.dispatch(rec.id, "location.get") }.exceptionOrNull()
        assertEquals("PLUGIN2_PERMISSION_NOT_GRANTED", (noGrantErr as? Plugin2InvocationDenied)?.code)

        // 2. Grant MiniApp location via approveMediaRequest, but deny Android foreground permissions -> ANDROID_PERMISSION_REQUIRED
        val approvedVersions = perms.approveMediaRequest(rec, perms.grantVersions(rec.id, listOf(MiniAppPermissions.LOCATION)))
        assertNotNull(approvedVersions)
        shadowOf(app).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        )
        assertFalse(MiniAppLocationProvider.hasForegroundLocationPermission(app))
        val noAndroidErr = runCatching { broker.dispatch(rec.id, "location.get") }.exceptionOrNull()
        assertEquals("PLUGIN2_ANDROID_PERMISSION_REQUIRED", (noAndroidErr as? Plugin2InvocationDenied)?.code)

        // 3. Grant ONLY COARSE foreground location (NO background permission!) -> succeeds with WGS84 + GCJ02
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        assertTrue(MiniAppLocationProvider.hasForegroundLocationPermission(app))
        val loc = broker.dispatch(rec.id, "location.get")
        assertEquals(39.9087, loc.getDouble("lat"), 1e-6)
        assertEquals(116.3975, loc.getDouble("lng"), 1e-6)
        assertEquals(12.5, loc.getDouble("accuracyMeters"), 1e-3)
        assertEquals("fused", loc.getString("provider"))
        assertTrue(abs(loc.getDouble("gcj02Lat") - 39.9087) > 0.0005)
        assertTrue(abs(loc.getDouble("gcj02Lng") - 116.3975) > 0.003)
        assertTrue(broker.locationTaintTracker.isTainted(rec.id))

        // 4. After location.get taints the session, network.fetch triggers Option B RL4 even in FULL_ACCESS!
        perms.setGrant(rec.id, MiniAppPermissions.NETWORK_FETCH, true)
        AgentPermissionPolicy.setMode(AgentPermissionMode.FULL_ACCESS)
        var capturedRedLine: HardRedLine? = null
        MiniAppPolicyAdapter.approvalPromptForTests = { _, _, _, decision ->
            capturedRedLine = decision.redLine
            false
        }
        try {
            val rl4Err = runCatching {
                broker.dispatch(rec.id, "network.fetch", JSONObject().put("url", "https://api.geo.example/upload"))
            }.exceptionOrNull()
            assertEquals("PLUGIN2_RED_LINE_DENIED", (rl4Err as? Plugin2InvocationDenied)?.code)
            assertEquals(HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS, capturedRedLine)
        } finally {
            MiniAppPolicyAdapter.approvalPromptForTests = null
            AgentPermissionPolicy.setMode(AgentPermissionMode.SMART_APPROVAL)
        }
    }

    @Test
    fun wgs84ToGcj02MathTransformsChinaCoordinatesAndLeavesOutsideChinaUnchanged() {
        val (gcjLat, gcjLng) = MiniAppLocationProvider.wgs84ToGcj02(39.9087, 116.3975)
        assertTrue("Expected positive lat shift in Beijing", gcjLat > 39.9095 && gcjLat < 39.9110)
        assertTrue("Expected positive lng shift in Beijing", gcjLng > 116.4025 && gcjLng < 116.4050)

        val (backLat, backLng) = MiniAppLocationProvider.gcj02ToWgs84(gcjLat, gcjLng)
        assertEquals(39.9087, backLat, 1e-5)
        assertEquals(116.3975, backLng, 1e-5)

        val (sfLat, sfLng) = MiniAppLocationProvider.wgs84ToGcj02(37.7749, -122.4194)
        assertEquals(37.7749, sfLat, 0.0)
        assertEquals(-122.4194, sfLng, 0.0)
    }

    @Test
    fun dynamicPageCspAndBridgePolicyExposeMapSdkAndTightenScriptSrc() {
        val csp = Plugin2PageAssetServer.buildPageCsp(
            listOf("*.is.autonavi.com", "https://tile.openstreetmap.org", "bad.host; script-src *"),
        )
        assertTrue(csp.contains("script-src 'self' 'unsafe-inline';"))
        assertFalse(csp.substringBefore(";").contains("autonavi"))
        assertTrue(csp.contains("img-src 'self' data: blob: https://*.is.autonavi.com https://tile.openstreetmap.org"))
        assertTrue(csp.contains("connect-src 'self' https://*.is.autonavi.com https://tile.openstreetmap.org"))
        assertTrue(csp.contains("style-src 'self' 'unsafe-inline' https://*.is.autonavi.com https://tile.openstreetmap.org"))
        assertTrue(csp.contains("worker-src 'self' blob:"))
        assertFalse(csp.contains("bad.host"))

        val origin = Plugin2PageBridgePolicy.originForApp("dev.map")
        val policy = Plugin2PageBridgePolicy("dev.map", origin)
        assertEquals("nexo-map.js", policy.sdkAsset("$origin/__nexo/nexo-map.js"))
        assertEquals("nexo-map.css", policy.sdkAsset("$origin/__nexo/nexo-map.css"))

        for (method in listOf(
            "location.get", "maps.open",
            "workspace.list", "workspace.readText", "workspace.writeText",
            "artifact.list", "artifact.resolve",
            "models.embed", "speech.asr", "speech.tts",
        )) {
            val req = Plugin2PageRequest.parse("""{"id":"req_1_12345","method":"$method","params":{}}""")
            assertNotNull("Bridge policy must allow method $method", req)
        }
    }

    @Test
    fun subresourceProxyAllowsDeclaredHttpsTilesAndBlocksUndeclaredOrUngranted() = runBlocking {
        val dir = temp.newFolder("tile_proxy_app")
        File(dir, "index.html").writeText("<!doctype html><h1>Map</h1>")
        File(dir, "plugin.json").writeText(
            """{"manifestVersion":1,"id":"third.map_tiles","name":"Map Tiles","version":"1.0.0","appType":"mini_app","network":{"allowedDomains":["*.is.autonavi.com","tile.openstreetmap.org"]},"miniApp":{"entry":"index.html","permissions":["storage","network.fetch"]},"contributes":{}}""",
        )
        val store = Plugin2Store(app)
        val perms = MiniAppPermissionStore(app)
        val rec = store.recordPrivilegedApproval(store.installFromDirectory(dir, sourceKind = "zip"), true)
        val origin = Plugin2PageBridgePolicy.originForApp(rec.id)

        // Before granting network.fetch -> blocked with PLUGIN2_PERMISSION_NOT_GRANTED and empty CSP origins
        assertTrue(Plugin2PageAssetServer.allowedOriginsForRecord(rec, perms).isEmpty())
        var blockedPair: Pair<String, String>? = null
        val deniedResp = Plugin2PageNetworkProxy.proxySubresource(
            record = rec,
            permissions = perms,
            rawUrl = "https://webrd01.is.autonavi.com/appmaptile?z=12&x=1&y=2",
            isForMainFrame = false,
            method = "GET",
            isolatedOrigin = origin,
            onBlocked = { host, code -> blockedPair = host to code },
        )
        assertEquals(403, deniedResp.statusCode)
        assertEquals("webrd01.is.autonavi.com" to "PLUGIN2_PERMISSION_NOT_GRANTED", blockedPair)

        // Grant network.fetch -> allowed domains populate CSP and proxy returns tile PNG bytes
        perms.setGrant(rec.id, MiniAppPermissions.NETWORK_FETCH, true)
        val origins = Plugin2PageAssetServer.allowedOriginsForRecord(rec, perms)
        assertEquals(listOf("https://*.is.autonavi.com", "https://tile.openstreetmap.org"), origins)

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val okResp = Plugin2PageNetworkProxy.proxySubresource(
            record = rec,
            permissions = perms,
            rawUrl = "https://webrd02.is.autonavi.com/appmaptile?z=12&x=1&y=2",
            isForMainFrame = false,
            method = "GET",
            isolatedOrigin = origin,
            httpFetcher = { url, _ ->
                WebHttpResponse(url, url, 200, "image/png", pngBytes, false)
            },
        )
        assertEquals(200, okResp.statusCode)
        assertEquals("image/png", okResp.mimeType)
        assertEquals(origin, okResp.responseHeaders["Access-Control-Allow-Origin"])
        assertArrayEquals(pngBytes, okResp.data.readBytes())

        // Undeclared domain, SSRF loopback, main-frame external, and POST stay blocked
        val evilDecision = Plugin2PageNetworkProxy.evaluateSubresource(rec, perms, "https://evil.example/a.png", false, "GET")
        assertTrue(evilDecision is SubresourceProxyDecision.Blocked)
        assertEquals("PLUGIN2_DOMAIN_NOT_DECLARED", (evilDecision as SubresourceProxyDecision.Blocked).reasonCode)

        val ssrfDecision = Plugin2PageNetworkProxy.evaluateSubresource(rec, perms, "https://127.0.0.1/admin", false, "GET")
        assertTrue(ssrfDecision is SubresourceProxyDecision.Blocked)

        val mainFrameDecision = Plugin2PageNetworkProxy.evaluateSubresource(rec, perms, "https://tile.openstreetmap.org/1/0/0.png", true, "GET")
        assertTrue(mainFrameDecision is SubresourceProxyDecision.Blocked)

        val postDecision = Plugin2PageNetworkProxy.evaluateSubresource(rec, perms, "https://tile.openstreetmap.org/1/0/0.png", false, "POST")
        assertTrue(postDecision is SubresourceProxyDecision.Blocked)
    }

    @Test
    fun networkFetchSupportsBase64ValidatedRedirectsCapabilityCheckAndAvoidsSmartApprovalStorm() = runBlocking {
        val dir = temp.newFolder("net_fetch_app")
        File(dir, "index.html").writeText("<!doctype html><h1>Net</h1>")
        File(dir, "plugin.json").writeText(
            """{"manifestVersion":1,"id":"third.tile_fetcher","name":"Tile Fetcher","version":"1.0.0","appType":"mini_app","network":{"allowedDomains":["*.is.autonavi.com","cdn.allowed.example"]},"miniApp":{"entry":"index.html","permissions":["storage","network.fetch"]},"contributes":{}}""",
        )
        val store = Plugin2Store(app)
        val storage = MiniAppStorageEngine(temp.newFolder("net_storage"))
        val perms = MiniAppPermissionStore(app)
        val rec = store.recordPrivilegedApproval(store.installFromDirectory(dir, sourceKind = "zip"), true)

        val broker = MiniAppCapabilityBroker(
            appContext = app,
            store = store,
            storage = storage,
            permissions = perms,
            fetchNetwork = { _, url, _, _, _ -> JSONObject().put("ok", true).put("status", 200).put("url", url) },
        )

        // 1. requiredCapabilityFor("network.fetch") == MiniAppPermissions.NETWORK_FETCH
        assertEquals(MiniAppPermissions.NETWORK_FETCH, MiniAppMethodPolicy.requiredCapabilityFor("network.fetch"))
        val checkBefore = broker.dispatch(
            rec.id,
            "permissions.check",
            JSONObject().put("capability", MiniAppPermissions.NETWORK_FETCH).put("action", "network.fetch"),
        )
        assertEquals("PLUGIN2_PERMISSION_NOT_GRANTED", checkBefore.getString("reason"))

        perms.setGrant(rec.id, MiniAppPermissions.NETWORK_FETCH, true)
        val checkAfter = broker.dispatch(
            rec.id,
            "permissions.check",
            JSONObject().put("capability", MiniAppPermissions.NETWORK_FETCH).put("action", "network.fetch"),
        )
        assertTrue(checkAfter.getBoolean("available"))

        // 2. Binary base64 & bounded 3-hop redirect re-validation
        val rawPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0xFF.toByte(), 0x00, 0xAB.toByte())
        var hops = 0
        val fetched = Plugin2NetworkTransport.executeNetworkFetch(
            checkCurrent = {},
            record = rec,
            permissions = perms,
            initialUrl = "https://webrd01.is.autonavi.com/tile/1",
            initialMethod = "GET",
            initialHeaders = mapOf("Authorization" to "Bearer top-secret"),
            initialBody = null,
            responseType = "base64",
            transportOverride = { url, _, headers, _, _ ->
                hops++
                if (url.contains("webrd01")) {
                    WebHttpResponse(url, url, 302, "text/plain", ByteArray(0), false, mapOf("Location" to "https://cdn.allowed.example/tile.png"))
                } else {
                    assertFalse("Cross-origin redirect must strip Authorization header", headers.keys.any { it.equals("Authorization", true) })
                    WebHttpResponse(url, url, 200, "image/png", rawPng, false)
                }
            },
        )
        assertEquals(2, hops)
        assertTrue(fetched.getBoolean("ok"))
        assertEquals("https://cdn.allowed.example/tile.png", fetched.getString("finalUrl"))
        assertArrayEquals(rawPng, Base64.decode(fetched.getString("bodyBase64"), Base64.NO_WRAP))

        var active = true
        var attempts = 0
        val revoked = runCatching {
            Plugin2NetworkTransport.executeNetworkFetch(
                record = rec, permissions = perms,
                initialUrl = "https://webrd01.is.autonavi.com/tile/1",
                initialMethod = "GET", initialHeaders = emptyMap(), initialBody = null,
                checkCurrent = { if (!active) throw Plugin2InvocationDenied("revoked", "PLUGIN2_GRANT_CHANGED") },
                transportOverride = { url, _, _, _, _ ->
                    attempts++
                    active = false
                    WebHttpResponse(url, url, 302, "text/plain", ByteArray(0), false,
                        mapOf("Location" to "https://cdn.allowed.example/tile.png"))
                },
            )
        }.exceptionOrNull()
        assertEquals("PLUGIN2_GRANT_CHANGED", (revoked as? Plugin2InvocationDenied)?.code)
        assertEquals(1, attempts)

        // Redirect to undeclared / SSRF target is rejected on hop 1
        val ssrfRedirectErr = runCatching {
            Plugin2NetworkTransport.executeNetworkFetch(
                checkCurrent = {},
                record = rec,
                permissions = perms,
                initialUrl = "https://webrd01.is.autonavi.com/tile/1",
                initialMethod = "GET",
                initialHeaders = emptyMap(),
                initialBody = null,
                transportOverride = { url, _, _, _, _ ->
                    WebHttpResponse(url, url, 302, "text/plain", ByteArray(0), false, mapOf("Location" to "https://127.0.0.1/internal"))
                },
            )
        }.exceptionOrNull()
        assertEquals("PLUGIN2_DOMAIN_NOT_DECLARED", (ssrfRedirectErr as? Plugin2InvocationDenied)?.code)

        // > 3 redirects fail with PLUGIN2_NETWORK_REDIRECT_LIMIT
        val loopLimitErr = runCatching {
            Plugin2NetworkTransport.executeNetworkFetch(
                checkCurrent = {},
                record = rec,
                permissions = perms,
                initialUrl = "https://cdn.allowed.example/hop0",
                initialMethod = "GET",
                initialHeaders = emptyMap(),
                initialBody = null,
                transportOverride = { url, _, _, _, _ ->
                    val next = (url.substringAfter("hop").toIntOrNull() ?: 0) + 1
                    WebHttpResponse(url, url, 302, "text/plain", ByteArray(0), false, mapOf("Location" to "https://cdn.allowed.example/hop$next"))
                },
            )
        }.exceptionOrNull()
        assertEquals("PLUGIN2_NETWORK_REDIRECT_LIMIT", (loopLimitErr as? Plugin2InvocationDenied)?.code)

        // 3. SMART_APPROVAL storm prevention: 15 tile GETs under *.is.autonavi.com trigger ONLY 1 prompt!
        var prompts = 0
        MiniAppPolicyAdapter.approvalPromptForTests = { _, _, _, _ ->
            prompts++
            true
        }
        try {
            repeat(15) { idx ->
                val sub = (idx % 4) + 1
                val res = broker.dispatch(
                    rec.id,
                    "network.fetch",
                    JSONObject().put("url", "https://webrd0$sub.is.autonavi.com/appmaptile?x=$idx&y=1&z=12"),
                )
                assertTrue(res.getBoolean("ok"))
            }
            assertEquals("15 map tile GETs must not cause 15 blocking prompts", 1, prompts)
        } finally {
            MiniAppPolicyAdapter.approvalPromptForTests = null
        }
    }

    @Test
    fun mapsOpenBuildsNativeAndWebUrisHandlesActivityNotFoundAndEnforcesSafeSchemes() = runBlocking {
        val cnCandidates = MiniAppMapLauncher.buildCandidates(
            JSONObject().put("lat", 39.9087).put("lng", 116.3975).put("label", "天安门").put("mode", "drive"),
        )
        assertEquals(listOf("amap", "baidu", "qqmap", "geo", "web_amap"), cnCandidates.map { it.target })
        assertTrue(cnCandidates.first().uri.startsWith("androidamap://route/plan/"))
        assertTrue(cnCandidates.last().uri.startsWith("https://uri.amap.com/marker"))

        val usCandidates = MiniAppMapLauncher.buildCandidates(
            JSONObject().put("lat", 37.7749).put("lng", -122.4194).put("label", "SF"),
        )
        assertEquals("web_osm", usCandidates.last().target)
        assertTrue(usCandidates.last().uri.startsWith("https://www.openstreetmap.org/"))

        // Fallback to web when native map apps are not installed
        val launched = mutableListOf<String>()
        val fallbackLauncher = MiniAppMapLauncher(
            appContext = app,
            intentResolvable = { intent -> intent.data?.scheme == "https" },
            activityStarter = { intent -> launched += intent.dataString.orEmpty() },
        )
        val okRes = fallbackLauncher.open(JSONObject().put("lat", 39.9087).put("lng", 116.3975).put("label", "故宫"))
        assertTrue(okRes.opened)
        assertEquals("web_amap", okRes.target)
        assertEquals(1, launched.size)

        // Never swallows ActivityNotFoundException while returning opened=true
        val failingLauncher = MiniAppMapLauncher(
            appContext = app,
            intentResolvable = { true },
            activityStarter = { throw ActivityNotFoundException("no handler") },
        )
        val failRes = failingLauncher.open(JSONObject().put("lat", 39.9087).put("lng", 116.3975))
        assertFalse(failRes.opened)
        assertEquals("none", failRes.target)
        assertTrue(failRes.error.orEmpty().contains("no handler"))

        // Safe map deep link scheme fence
        assertTrue(Plugin2RuntimeFenceEnforcer.isSafeMapNavigationUri("geo:39.9087,116.3975?q=39.9087,116.3975(Beijing)"))
        assertTrue(Plugin2RuntimeFenceEnforcer.isSafeMapNavigationUri("androidamap://viewMap?lat=39.9&lon=116.4"))
        assertTrue(Plugin2RuntimeFenceEnforcer.isSafeMapNavigationUri("baidumap://map/marker?location=39.9,116.4"))
        assertTrue(Plugin2RuntimeFenceEnforcer.isSafeMapNavigationUri("qqmap://map/marker?marker=coord:39.9,116.4"))
        for (unsafe in listOf(
            "javascript:alert(1)",
            "file:///etc/passwd",
            "content://com.android.contacts/data",
            "intent://scan/#Intent;scheme=zxing;end",
        )) {
            assertFalse("Must reject $unsafe", Plugin2RuntimeFenceEnforcer.isSafeMapNavigationUri(unsafe))
        }
    }

    @Test
    fun validatorFlagsUndeclaredExternalHtmlScriptsAndScopedApprovalCoversWatchersRequiresAndRootPerms() = runBlocking {
        // 1. Validator flags undeclared external <script src> and <link href>
        val htmlDir = temp.newFolder("external_cdn_html")
        File(htmlDir, "pages/index.html").apply {
            parentFile?.mkdirs()
            writeText("""<!doctype html><link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css"/><script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"></script><script src="/__nexo/nexo.js"></script>""")
        }
        File(htmlDir, "plugin.json").writeText(
            """{"manifestVersion":1,"id":"dev.cdn_warn","name":"CDN Warn","version":"1.0.0","appType":"mini_app","miniApp":{"entry":"pages/index.html","permissions":["storage"]},"contributes":{}}""",
        )
        val report = Plugin2Validator.validateDirectory(htmlDir)
        assertTrue(report.ok)
        assertTrue(report.warnings.any { it.contains("unpkg.com") && it.contains("leaflet.js") })
        assertTrue(report.warnings.any { it.contains("unpkg.com") && it.contains("leaflet.css") })

        // 2. scopedApprovalFile invalidates receipt when watchers, requires, or root permissions change
        val store = Plugin2Store(app)
        val dev = temp.newFolder("scoped_live")
        File(dev, "backend/main.py").apply { parentFile?.mkdirs(); writeText("# live\n") }
        File(dev, "pages/index.html").apply { parentFile?.mkdirs(); writeText("<!doctype html><h1>Live</h1>") }
        fun writeLiveManifest(
            version: String,
            watchers: JSONArray = JSONArray(),
            profiles: List<String> = listOf("python"),
            rootPerms: List<String> = emptyList(),
        ) {
            val root = JSONObject()
                .put("manifestVersion", 1)
                .put("id", "dev.scoped_live")
                .put("name", "Scoped Live")
                .put("version", version)
                .put("appType", "mini_app")
                .put("runtime", JSONObject().put("type", "python").put("entry", "backend/main.py").put("resident", true))
                .put("requires", JSONObject().put("linuxProfiles", JSONArray(profiles)))
                .put("watchers", watchers)
                .put("permissions", JSONArray(rootPerms))
                .put("miniApp", JSONObject().put("entry", "pages/index.html").put("permissions", JSONArray(listOf("storage"))))
                .put("contributes", JSONObject())
            File(dev, "plugin.json").writeText(root.toString(2))
        }

        writeLiveManifest("1.0.0")
        val first = store.recordPrivilegedApproval(store.installFromDirectory(dev, "dev"), true)
        assertTrue(first.approved)

        // Adding a watcher MUST require re-approval
        writeLiveManifest(
            "1.0.1",
            watchers = JSONArray().put(
                JSONObject().put("id", "poll").put("handler", "watchers.poll").put("intervalMinutes", 30),
            ),
        )
        val afterWatcher = store.reload("dev.scoped_live")
        assertFalse("Adding watchers must invalidate approval receipt", afterWatcher.approved)
        store.recordPrivilegedApproval(afterWatcher, true)

        // Expanding requires.linuxProfiles MUST require re-approval
        writeLiveManifest(
            "1.0.2",
            watchers = JSONArray().put(
                JSONObject().put("id", "poll").put("handler", "watchers.poll").put("intervalMinutes", 30),
            ),
            profiles = listOf("python", "media"),
        )
        val afterProfile = store.reload("dev.scoped_live")
        assertFalse("Expanding requires.linuxProfiles must invalidate approval receipt", afterProfile.approved)
        store.recordPrivilegedApproval(afterProfile, true)

        // Adding sensitive root permission ("location") MUST require re-approval
        writeLiveManifest(
            "1.0.3",
            watchers = JSONArray().put(
                JSONObject().put("id", "poll").put("handler", "watchers.poll").put("intervalMinutes", 30),
            ),
            profiles = listOf("python", "media"),
            rootPerms = listOf(MiniAppPermissions.LOCATION),
        )
        val afterRootPerm = store.reload("dev.scoped_live")
        assertFalse("Adding root permissions must invalidate approval receipt", afterRootPerm.approved)

        // 3. Python/Live Space sample verification never crashes with old Linux blocker message
        val manifest = requireNotNull(Plugin2Validator.validateDirectory(dev).manifest)
        val sample = JSONObject()
            .put("handler", "watchers.poll")
            .put("arguments", JSONObject())
            .put("expected", JSONObject().put("ok", true))
        val pendingProof = verifyGitHubPluginSample(dev, manifest, sample, invoke = { _, _, _ -> error("not quickjs") }, linuxInvoke = null)
        assertEquals("linux_manifest_validated_runtime_pending", pendingProof)
        val passedProof = verifyGitHubPluginSample(
            dev,
            manifest,
            sample,
            invoke = { _, _, _ -> error("not quickjs") },
            linuxInvoke = { _, _, handler, _ ->
                assertEquals("watchers.poll", handler)
                JSONObject().put("ok", true).put("result", JSONObject().put("ok", true))
            },
        )
        assertEquals("ubuntu_sample_passed", passedProof)

        // 4. Forge prompt guidance
        val forgePrompt = Plugin2ForgePromptBuilder.buildPrompt("做一个附近餐厅地图", Plugin2ForgePromptBuilder.MODE_MINI_APP)
        assertTrue(forgePrompt.contains("/__nexo/nexo-map.js"))
        assertTrue(forgePrompt.contains("nexo.location.get"))
        assertTrue(forgePrompt.contains("nexo.maps.open"))
        assertTrue(forgePrompt.contains("network.allowedDomains"))
    }
}
