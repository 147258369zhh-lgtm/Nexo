package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRequest
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessResult
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRunner
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MiniAppRuntimeAndBrokerTest {
    @get:Rule
    val temp = TemporaryFolder()

    @org.junit.Before
    fun initSettings() {
        SettingsDataStore.init(RuntimeEnvironment.getApplication())
    }

    @Test
    fun ubuntuLinuxPluginsExposeToolsAndExecuteViaControlledSubprocessRunner() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val manager = Plugin2RuntimeManager.get(app)
        val ids = listOf("fixture.ubuntupython", "fixture.ubuntunode", "fixture.activequickjs")
        try {
            for ((index, runtime) in listOf("python", "javascript", "quickjs").withIndex()) {
                val id = ids[index]
                val source = temp.newFolder("runtime_$runtime")
                val entry = if (runtime == "python") "main.py" else "main.js"
                File(source, entry).writeText("// fixture")
                File(source, "schema.json").writeText("""{"type":"object"}""")
                File(source, "plugin.json").writeText(
                    """{"manifestVersion":1,"id":"$id","name":"$runtime","version":"1.0.0",
                        "runtime":{"type":"$runtime","entry":"$entry"},
                        "contributes":{"tools":[{"id":"run","title":"Run","description":"fixture","handler":"main","inputSchema":"schema.json"}]}}""",
                )
                val installed = manager.store.recordPrivilegedApproval(manager.store.installFromDirectory(source), true)
                assertTrue(installed.enabled)
            }
            val activeIds = manager.store.activeTools().map { it.plugin.id }.toSet()
            assertTrue(ids.all { it in activeIds })

            // 1. Unavailable Ubuntu runner reports PLUGIN2_LINUX_UNAVAILABLE cleanly without tripping circuit breaker.
            manager.bindUbuntuSubprocessRunner {
                object : UbuntuSubprocessRunner {
                    override fun isAvailable(requireRootless: Boolean): Boolean = false
                    override suspend fun run(request: UbuntuSubprocessRequest): UbuntuSubprocessResult =
                        error("should not invoke when unavailable")
                }
            }
            for (id in ids.take(2)) {
                val installed = requireNotNull(manager.store.findRecord(id))
                val failure = runCatching {
                    manager.invokeHandler(id, "main", expectedRecord = installed)
                }.exceptionOrNull()
                assertEquals("PLUGIN2_LINUX_UNAVAILABLE", (failure as? Plugin2InvocationDenied)?.code)
                assertTrue(requireNotNull(manager.store.findRecord(id)).enabled)
            }

            // 2. Ready Ubuntu runner executes Python and Node handlers over JSON-RPC 2.0.
            manager.bindUbuntuSubprocessRunner {
                object : UbuntuSubprocessRunner {
                    override fun isAvailable(requireRootless: Boolean): Boolean = true
                    override suspend fun run(request: UbuntuSubprocessRequest): UbuntuSubprocessResult {
                        val req = JSONObject(request.env.getValue("NEXO_PLUGIN_RPC_REQUEST"))
                        val id = req.getInt("id")
                        val pluginId = request.env.getValue("NEXO_PLUGIN_ID")
                        val reply = JSONObject()
                            .put("jsonrpc", "2.0")
                            .put("id", id)
                            .put("result", JSONObject().put("engine", "ubuntu").put("pluginId", pluginId))
                        return UbuntuSubprocessResult(exitCode = 0, stdout = reply.toString() + "\n")
                    }
                }
            }
            for (id in ids.take(2)) {
                val installed = requireNotNull(manager.store.findRecord(id))
                val out = manager.invokeHandler(id, "main", JSONObject().put("x", 1), expectedRecord = installed)
                assertEquals("ubuntu", out.getString("engine"))
                assertEquals(id, out.getString("pluginId"))
            }
        } finally {
            manager.resetUbuntuSubprocessRunner()
            ids.forEach { id -> manager.store.findRecord(id)?.let { manager.uninstallApp(id) } }
        }
    }

    @Test
    fun pendingMediaConsentAndDeliveryRequireUnchangedGrantsForEveryResource() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = Plugin2Store(app)
        val permissions = MiniAppPermissionStore(app)
        val source = temp.newFolder("media")
        File(source, "index.html").writeText("<!doctype html>")
        File(source, "plugin.json").writeText(
            """{"manifestVersion":1,"id":"fixture.media","name":"Media","version":"1.0.0",
                "miniApp":{"entry":"index.html","permissions":["camera","microphone"]},"contributes":{}}""",
        )
        val record = store.recordPrivilegedApproval(store.installFromDirectory(source), true)
        val camera = MiniAppPermissions.CAMERA
        val mic = MiniAppPermissions.MICROPHONE
        val capabilities = listOf(camera, mic)
        fun versions() = permissions.grantVersions(record.id, capabilities)
        val first = versions()
        assertFalse(permissions.useCurrentGrants(record, first) { error("Unapproved capture") })
        permissions.setGrant(record.id, mic, true)
        permissions.setGrant(record.id, mic, false)
        assertEquals(null, permissions.approveMediaRequest(record, first))
        assertFalse(permissions.isGranted(record, camera))
        val approved = requireNotNull(permissions.approveMediaRequest(record, versions()))
        var calls = 0
        assertTrue(permissions.useCurrentGrants(record, approved) { calls++ })
        permissions.setGrant(record.id, camera, false)
        permissions.setGrant(record.id, camera, true)
        assertFalse(permissions.useCurrentGrants(record, approved) { calls++ })
        assertTrue(permissions.useCurrentGrants(record, approved.filterKeys { it == mic }) { calls++ })
        assertTrue(permissions.useCurrentGrants(record, versions()) { calls++ })
        assertEquals(3, calls)
    }

    @Test
    fun perAppOriginIsolatesDifferentMiniApps() {
        val originA = Plugin2PageBridgePolicy.originForApp(MiniAppShowcaseCatalog.ID_FIELD_INSPECTION)
        val originB = Plugin2PageBridgePolicy.originForApp(MiniAppShowcaseCatalog.ID_DATA_STUDIO)
        assertNotEquals(originA, originB)
        assertTrue(originA.endsWith(".miniapp.nexo.local"))
        assertTrue(originB.endsWith(".miniapp.nexo.local"))

        val policyA = Plugin2PageBridgePolicy("nexo.field_inspection", originA)
        val pageA = policyA.pageUrl("pages/index.html")
        assertTrue(policyA.acceptsSender(originA, mainFrame = true, currentUrl = pageA))
        assertFalse(policyA.acceptsSender(originB, mainFrame = true, currentUrl = pageA))
        assertFalse(policyA.acceptsSender(originA, mainFrame = true, currentUrl = "$originA/plugin/nexo.data_studio/pages/index.html"))

        // Backward-compatible default origin preserved for legacy plugin callers
        assertEquals(PLUGIN2_PAGE_ORIGIN, Plugin2PageBridgePolicy("legacy").origin)
    }

    @Test
    fun twoDistinctShowcaseAppsHaveIsolatedSqliteAndKvPersistence() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = Plugin2Store(app)
        val storage = MiniAppStorageEngine(temp.newFolder("isolated_data"))
        val perms = MiniAppPermissionStore(app)
        val broker = MiniAppCapabilityBroker(app, store, storage, perms)

        val dirA = MiniAppShowcaseCatalog.writeFieldInspectionV1(temp.newFolder("showcase_a"))
        val dirB = MiniAppShowcaseCatalog.writeDataStudio(temp.newFolder("showcase_b"))
        val recA = store.recordPrivilegedApproval(store.installFromDirectory(dirA, "showcase"), true)
        val recB = store.recordPrivilegedApproval(store.installFromDirectory(dirB, "showcase"), true)

        assertTrue(recA.manifest.isMiniApp)
        assertTrue(recB.manifest.isMiniApp)
        assertNotEquals(recA.manifest.miniApp?.themeColor, recB.manifest.miniApp?.themeColor)

        // Write different tables & KV keys to App A and App B
        broker.dispatch(recA.id, "db.migrate", JSONObject()
            .put("targetVersion", 1)
            .put("statements", JSONArray().put("CREATE TABLE IF NOT EXISTS work_orders (id INTEGER PRIMARY KEY, site TEXT)")))
        broker.dispatch(recA.id, "db.execute", JSONObject()
            .put("sql", "INSERT INTO work_orders (site) VALUES (?)")
            .put("args", JSONArray().put("配电室#1")))
        broker.dispatch(recA.id, "storage.set", JSONObject().put("key", "mode").put("value", "field"))

        broker.dispatch(recB.id, "db.migrate", JSONObject()
            .put("targetVersion", 1)
            .put("statements", JSONArray().put("CREATE TABLE IF NOT EXISTS metrics (id INTEGER PRIMARY KEY, label TEXT, val REAL)")))
        broker.dispatch(recB.id, "db.execute", JSONObject()
            .put("sql", "INSERT INTO metrics (label, val) VALUES (?, ?)")
            .put("args", JSONArray().put("GMV").put(998)))
        broker.dispatch(recB.id, "storage.set", JSONObject().put("key", "mode").put("value", "studio"))

        // Verify App B cannot see App A's KV key or tables, and ATTACH DATABASE is blocked
        val modeB = broker.dispatch(recB.id, "storage.get", JSONObject().put("key", "mode"))
        assertEquals("studio", modeB.getString("value"))
        val aTablesInB = runCatching {
            broker.dispatch(recB.id, "db.query", JSONObject().put("sql", "SELECT * FROM work_orders"))
        }.exceptionOrNull()
        assertNotNull(aTablesInB)

        assertThrows(IllegalArgumentException::class.java) {
            storage.dbExecute(recB.id, "ATTACH DATABASE '${storage.dbFileFor(recA.id).absolutePath}' AS other")
        }

        // Simulate app close & reopen -> data remains persisted in physically separate DBs
        storage.closeAll()
        val persistedA = broker.dispatch(recA.id, "db.query", JSONObject().put("sql", "SELECT site FROM work_orders"))
        assertEquals("配电室#1", persistedA.getJSONArray("rows").getJSONObject(0).getString("site"))
        val persistedB = broker.dispatch(recB.id, "db.query", JSONObject().put("sql", "SELECT label, val FROM metrics"))
        assertEquals("GMV", persistedB.getJSONArray("rows").getJSONObject(0).getString("label"))
    }

    @Test
    fun losslessV1ToV2UpgradeAndRollbackPreservesUserData() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = Plugin2Store(app)
        val storage = MiniAppStorageEngine(temp.newFolder("upgrade_data"))
        val perms = MiniAppPermissionStore(app)
        val broker = MiniAppCapabilityBroker(app, store, storage, perms)

        val v1Dir = MiniAppShowcaseCatalog.writeFieldInspectionV1(temp.newFolder("insp_v1"))
        val v1 = store.recordPrivilegedApproval(store.installFromDirectory(v1Dir, "showcase"), true)
        broker.dispatch(v1.id, "db.migrate", JSONObject()
            .put("targetVersion", 1)
            .put("statements", JSONArray().put("CREATE TABLE work_orders (id INTEGER PRIMARY KEY AUTOINCREMENT, site TEXT, title TEXT)")))
        broker.dispatch(v1.id, "db.execute", JSONObject()
            .put("sql", "INSERT INTO work_orders (site, title) VALUES (?, ?)")
            .put("args", JSONArray().put("一期变电站").put("温度复测")))

        // Upgrade in-place to v2.0.0 & run schema migration v2
        MiniAppShowcaseCatalog.writeFieldInspectionV2(v1Dir)
        val v2 = store.installFromDirectory(v1Dir, "showcase")
        assertEquals("2.0.0", v2.version)
        assertTrue(v2.approved)
        assertTrue("1.0.0" in store.listSnapshots(v2.id))

        val migRes = broker.dispatch(v2.id, "db.migrate", JSONObject()
            .put("targetVersion", 2)
            .put("statements", JSONArray().put("ALTER TABLE work_orders ADD COLUMN signoff TEXT DEFAULT ''")))
        assertTrue(migRes.getBoolean("migrated"))
        assertEquals(2, migRes.getInt("version"))

        // Verify v1 record is preserved intact alongside new v2 column
        val rows = broker.dispatch(v2.id, "db.query", JSONObject().put("sql", "SELECT site, title, signoff FROM work_orders"))
            .getJSONArray("rows")
        assertEquals(1, rows.length())
        assertEquals("一期变电站", rows.getJSONObject(0).getString("site"))
        assertEquals("温度复测", rows.getJSONObject(0).getString("title"))

        // Invalid candidate claiming forbidden 'root' permission must fail static validator
        val badDir = temp.newFolder("bad_v3")
        MiniAppShowcaseCatalog.writeFieldInspectionV2(badDir)
        val badManifest = File(badDir, "plugin.json")
        badManifest.writeText(badManifest.readText().replace("\"notify\"", "\"root\""))
        val badReport = Plugin2Validator.validateDirectory(badDir)
        assertFalse(badReport.ok)
        assertTrue(badReport.errors.any { it.contains("root") })

        // Rollback v2 -> v1.0.0 restores v1 manifest cleanly
        val rolled = store.rollback(v2.id, "1.0.0")
        assertEquals("1.0.0", rolled.version)
    }

    @Test
    fun capabilityBrokerEnforcesGranularPermissionsRevocationAndBlocksRoot() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = Plugin2Store(app)
        val storage = MiniAppStorageEngine(temp.newFolder("broker_data"))
        val perms = MiniAppPermissionStore(app)
        val streamedChunks = mutableListOf<String>()
        val broker = MiniAppCapabilityBroker(
            appContext = app,
            store = store,
            storage = storage,
            permissions = perms,
            customModelInvoker = MiniAppModelInvoker { _, prompt, onChunk ->
                onChunk("洞察A：")
                onChunk("自然搜索贡献最高 (${prompt.take(8)})")
                "洞察A：自然搜索贡献最高"
            },
        )

        val dir = MiniAppShowcaseCatalog.writeDataStudio(temp.newFolder("studio_broker"))
        val rec = store.recordPrivilegedApproval(store.installFromDirectory(dir, "showcase"), true)
        val modelCheck = JSONObject().put("capability", MiniAppPermissions.MODELS_GENERATE).put("action", "models.stream")
        val modelBeforeGrant = broker.dispatch(rec.id, "permissions.check", modelCheck)
        assertFalse(modelBeforeGrant.getBoolean("available"))
        assertEquals("PLUGIN2_PERMISSION_NOT_GRANTED", modelBeforeGrant.getString("reason"))
        val unsupported = broker.dispatch(rec.id, "permissions.check", JSONObject()
            .put("capability", MiniAppPermissions.MODELS_GENERATE).put("action", "models.missing"))
        assertEquals("PLUGIN2_ACTION_UNSUPPORTED", unsupported.getString("reason"))

        // 1. models.generate requires explicit user consent -> denied by default
        val deniedErr = runCatching {
            broker.dispatch(rec.id, "models.generate", JSONObject().put("prompt", "分析样本数据"))
        }.exceptionOrNull()
        assertTrue(deniedErr is Plugin2InvocationDenied)

        // 2. Grant models.generate -> succeeds & streams chunks
        perms.setGrant(rec.id, MiniAppPermissions.MODELS_GENERATE, true)
        assertTrue(broker.dispatch(rec.id, "permissions.check", modelCheck).getBoolean("available"))
        val aiRes = broker.dispatch(rec.id, "models.stream", JSONObject().put("prompt", "分析样本数据")) { delta ->
            streamedChunks += delta
        }
        assertTrue(aiRes.getString("text").contains("自然搜索"))
        assertEquals(2, streamedChunks.size)

        // 3. Revoke models.generate -> immediate denial on next call
        perms.setGrant(rec.id, MiniAppPermissions.MODELS_GENERATE, false)
        assertFalse(broker.dispatch(rec.id, "permissions.check", modelCheck).getBoolean("available"))
        val revokedErr = runCatching {
            broker.dispatch(rec.id, "models.generate", JSONObject().put("prompt", "再次请求"))
        }.exceptionOrNull()
        assertTrue(revokedErr is Plugin2InvocationDenied)

        // 4. Root / Shell / Device calls are ALWAYS blocked
        val rootErr = runCatching {
            broker.dispatch(rec.id, "root.exec", JSONObject().put("cmd", "id"))
        }.exceptionOrNull()
        assertTrue(rootErr is Plugin2InvocationDenied)

        // 5. Safe Mode immediately suspends even previously granted storage capability
        store.setSafeMode(true)
        val safeModeErr = runCatching {
            broker.dispatch(rec.id, "storage.set", JSONObject().put("key", "k").put("value", "v"))
        }.exceptionOrNull()
        assertTrue(safeModeErr is Plugin2InvocationDenied)
        store.setSafeMode(false)

        // Audit log captures allowed & denied events
        val logs = broker.auditLogFlow.value
        assertTrue(logs.any { it.method == "models.stream" && it.allowed })
        assertTrue(logs.any { it.method == "root.exec" && !it.allowed })
        assertTrue(logs.any { it.method == "models.generate" && !it.allowed })
    }

    @Test
    fun nexusAppPackagerExportsWithoutSecretsAndReimportsCleanly() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = Plugin2Store(app)
        val storage = MiniAppStorageEngine(temp.newFolder("packager_data"))
        val src = MiniAppShowcaseCatalog.writeFieldInspectionV1(temp.newFolder("pack_src"))
        val rec = store.recordPrivilegedApproval(store.installFromDirectory(src, "showcase"), true)

        storage.kvSet(rec.id, "ui_theme", "cobalt")
        storage.kvSet(rec.id, "user_api_token", "sk-secret-must-never-leak")
        storage.kvSet(rec.id, "session_password", "pass123")

        val exportJson = storage.exportDataJson(rec.id)
        val zipBytes = ByteArrayOutputStream().use { out ->
            val archivedBytes = NexusAppPackager.exportToZip(rec, out, includeDataJson = exportJson)
            assertEquals(out.size().toLong(), archivedBytes)
            out.toByteArray()
        }
        val zipFile = File(temp.root, "field.nexusapp").apply { writeBytes(zipBytes) }

        val report = ByteArrayInputStream(zipBytes).use { input ->
            NexusAppPackager.inspectZip(input, temp.newFolder("inspect_tmp"))
        }
        assertTrue("Inspect errors: ${report.errors}", report.ok)
        assertEquals(MiniAppShowcaseCatalog.ID_FIELD_INSPECTION, report.pluginId)
        assertTrue(report.hasDataExport)

        val extractedData = NexusAppPackager.readDataExportFromZip(zipFile)!!
        assertTrue(extractedData.contains("cobalt"))
        assertFalse("Secret leaked into data_export.json!", extractedData.contains("sk-secret-must-never-leak"))
        assertFalse("Password leaked into data_export.json!", extractedData.contains("pass123"))

        // Clean re-import via Plugin2Store.installFromZipFile
        store.uninstall(rec.id)
        val reimported = store.installFromZipFile(zipFile)
        assertEquals(rec.id, reimported.id)
        assertEquals(rec.version, reimported.version)
    }

    @Test
    fun cleanScaffoldsSeparateToolOnlyAndBlankMiniApp() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val manager = Plugin2RuntimeManager.get(app)

        // 1. Headless tool-only scaffold: zero HTML files, real QuickJS sample test succeeds
        val toolDir = temp.newFolder("tool_only_proj")
        Plugin2Scaffold.create(toolDir, "dev.csv_parser", "CSV 解析工具", "tool-only")
        val toolReport = Plugin2Validator.validateDirectory(toolDir)
        assertTrue("tool-only errors: ${toolReport.errors}", toolReport.ok)
        assertEquals("tool", toolReport.manifest?.appType)
        assertTrue(toolDir.walkTopDown().none { it.extension.equals("html", ignoreCase = true) })

        val mainJs = File(toolDir, "dist/main.js")
        mainJs.writeText(
            """
            const handlers = {
              'tools.execute': async (args) => {
                const raw = String((args && args.input) || '');
                const parts = raw.split(',').map(s => s.trim()).filter(Boolean);
                return { count: parts.length, items: parts };
              }
            };
            """.trimIndent(),
        )
        assertFalse(Plugin2Scaffold.isStarterOnly(toolDir))
        val proof = Plugin2Development.prepareDevelopment(
            toolDir,
            "dev.csv_parser",
            JSONObject()
                .put("tool", "execute")
                .put("arguments", JSONObject().put("input", "alpha, beta, gamma"))
                .put("expected", JSONObject().put("count", 3).put("items", JSONArray(listOf("alpha", "beta", "gamma")))),
        ) { root, definition, sample ->
            verifyGitHubPluginSample(root, definition, sample) { code, handler, args ->
                assertEquals("tools.execute", handler)
                assertTrue(code.contains("split"))
                val items = args.getString("input").split(',').map { it.trim() }.filter { it.isNotEmpty() }
                JSONObject().put("ok", true).put("result", JSONObject().put("count", items.size).put("items", JSONArray(items)))
            }
        }
        assertTrue(proof.verification.isNotBlank())

        // 2. Blank mini-app scaffold: immersive UI with ZERO .nexo-card / ui.css / records.json boilerplate
        val miniDir = temp.newFolder("mini_app_proj")
        Plugin2Scaffold.create(miniDir, "dev.focus_timer", "专注计时器", "mini-app")
        val miniReport = Plugin2Validator.validateDirectory(miniDir)
        assertTrue("mini-app errors: ${miniReport.errors}", miniReport.ok)
        assertEquals("mini_app", miniReport.manifest?.appType)
        assertEquals("immersive", miniReport.manifest?.miniApp?.displayMode)

        val html = File(miniDir, "pages/index.html").readText()
        val appJs = File(miniDir, "pages/app.js").readText()
        assertFalse(html.contains("/__nexo/ui.css"))
        assertFalse(html.contains("nexo-card"))
        assertFalse(appJs.contains("records.json"))

        // Verify Agent tool actions (`permissions` & `export`) work cleanly on installed Mini App
        val store = manager.store
        val showcaseDir = MiniAppShowcaseCatalog.writeFieldInspectionV1(temp.newFolder("tool_showcase"))
        store.recordPrivilegedApproval(store.installFromDirectory(showcaseDir, "showcase"), true)
        val permsRes = JSONObject(
            Plugin2AgentTool.execute(
                app,
                JSONObject().put("action", "permissions").put("plugin_id", MiniAppShowcaseCatalog.ID_FIELD_INSPECTION),
            ),
        )
        assertTrue(permsRes.getBoolean("ok"))
        assertEquals("mini_app", permsRes.getString("app_type"))
        val exportRes = JSONObject(
            Plugin2AgentTool.execute(
                app,
                JSONObject().put("action", "export").put("plugin_id", MiniAppShowcaseCatalog.ID_FIELD_INSPECTION),
            ),
        )
        assertTrue(exportRes.getBoolean("ok"))
        assertTrue(exportRes.getBoolean("secrets_excluded"))
        assertTrue(File(exportRes.getString("package_path")).isFile)
    }
}
