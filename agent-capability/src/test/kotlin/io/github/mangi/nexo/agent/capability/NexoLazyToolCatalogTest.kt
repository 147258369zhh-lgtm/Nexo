package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.agent.model.AgentFileToolCatalog
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.zhh_lgtm.nexo.application.api.InMemoryCapabilityDirectory
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.ReplayPolicy
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoLazyToolCatalogTest {
    @Test fun activationAppendsAfterExistingSelectionRegardlessOfCatalogOrder() {
        val catalog = NexoLazyToolCatalog(
            InMemoryCapabilityDirectory(listOf(readFile, terminal)),
            toolAllowed = { true }, discoveryAllowed = { true }, initialToolIds = setOf("terminal"),
        )
        fun schema(name: String) = JSONObject().put("type", "function").put("function",
            JSONObject().put("name", name).put("parameters", JSONObject().put("type", "object")))
        val full = JSONArray().put(schema("read_file")).put(schema("terminal"))
        val before = catalog.localSchemas(full)
        val compactBefore = catalog.localSchemas(full, compact = true)
        assertTrue(catalog.execute("tool_activate", JSONObject().put("tool_id", "read_file"))!!.getBoolean("ok"))
        val after = catalog.localSchemas(full)
        val compactAfter = catalog.localSchemas(full, compact = true)
        assertEquals(compactBefore.getJSONObject(0).toString(), compactAfter.getJSONObject(0).toString())
        assertEquals("read_file", compactAfter.getJSONObject(1).getJSONObject("function").getString("name"))
        assertEquals(before.getJSONObject(0).toString(), after.getJSONObject(0).toString())
        assertEquals("read_file", after.getJSONObject(1).getJSONObject("function").getString("name"))
    }

    @Test fun exactLookupNeverSubstitutesAnUnrelatedToolOrExposesPrivateMetadata() {
        val browser = descriptor("browser_use", EffectClass.GUI_ACTION)
        val other = descriptor("skills_list", EffectClass.READ).copy(shortDescription = "browser use")
        var restricted = false
        var readOnly = true
        val catalog = NexoLazyToolCatalog(InMemoryCapabilityDirectory(listOf(browser, other, terminal)),
            toolAllowed = { !restricted || it != "browser_use" }, discoveryAllowed = { true },
            stageAllowed = { !readOnly || it == "skills_list" })
        fun search(query: String) = catalog.execute("tool_search", JSONObject().put("query", query))!!
        fun activate() = catalog.execute("tool_activate", JSONObject().put("tool_id", "browser_use"))!!
        val found = search("BROWSER_USE open").getJSONArray("tools")
        assertEquals(1, found.length())
        assertEquals("browser_use", found.getJSONObject(0).getString("tool_id"))
        assertEquals("WORKFLOW_READ_ONLY", found.getJSONObject(0).getString("code"))
        assertFalse(found.getJSONObject(0).getBoolean("available"))
        assertEquals("WORKFLOW_READ_ONLY", activate().getString("code"))
        readOnly = false
        assertTrue(activate().getBoolean("changed"))
        assertFalse(activate().getBoolean("changed"))
        assertEquals("next_model_round", activate().getString("available_from"))
        restricted = true
        assertTrue(catalog.activeToolIds().isEmpty())
        val hidden = search("browser_use")
        assertEquals(0, hidden.getJSONArray("tools").length())
        assertFalse(hidden.toString().contains(browser.shortDescription))
        assertEquals("TOOL_NOT_FOUND", search("missing_browser_use").getString("code"))
        restricted = false
        assertEquals(setOf("browser_use"), catalog.activeToolIds())
    }

    @Test fun activationAndPublicationShareLiveModelAndStageWithCapabilityRechecks() {
        var readOnly = false
        var permitted = true
        val catalog = NexoLazyToolCatalog(InMemoryCapabilityDirectory(listOf(readFile, terminal)),
            toolAllowed = { true }, discoveryAllowed = { true }, stageAllowed = { !readOnly || it == "read_file" },
            authorize = { if (permitted || it.id == "read_file") CapabilityAuthorization.Allowed
                else CapabilityAuthorization.Denied("NEEDS_PERMISSION", "fixture") })
        fun schema(name: String) = io.github.mangi.nexo.agent.model.AgentToolSchema.function(name, name,
            JSONObject().put("type", "object").put("properties", JSONObject().put("path", JSONObject().put("type", "string"))))
        val onlyReads = JSONArray().put(schema("read_file"))
        val both = JSONArray().put(schema("read_file")).put(schema("terminal"))
        val target = JSONObject().put("tool_id", "terminal")
        fun activate() = catalog.execute("tool_activate", target)!!
        catalog.updateModelSchemas(onlyReads, JSONArray())
        assertEquals("TOOL_NOT_OFFERED", activate().getString("code"))
        assertEquals(1, catalog.authorizedSchemas(both).length())
        catalog.updateModelSchemas(both, JSONArray())
        assertTrue(activate().getBoolean("ok"))
        repeat(100) {
            assertEquals("terminal", catalog.execute("tool_search", JSONObject().put("query", "terminal"))!!
                .getJSONArray("tools").getJSONObject(0).getString("tool_id"))
            val info = catalog.execute("tool_describe", target)!!
            assertTrue(info.getBoolean("active"))
            assertTrue(info.getJSONObject("parameters").getJSONObject("properties").has("path"))
            assertFalse(activate().getBoolean("changed"))
        }
        readOnly = true
        assertEquals(0, catalog.localSchemas(both, listOf("terminal")).length())
        assertEquals(1, catalog.authorizedSchemas(both).length())
        assertEquals("WORKFLOW_READ_ONLY", activate().getString("code"))
        readOnly = false
        permitted = false
        assertEquals("NEEDS_PERMISSION", activate().getString("code"))
        assertEquals("NEEDS_PERMISSION", catalog.dispatchDenial("terminal")!!.getString("code"))
        assertTrue(catalog.activeToolIds().isEmpty())
        permitted = true
        assertTrue(catalog.dispatchDenial("terminal") == null)
        assertEquals(1, catalog.localSchemas(both).length())
        assertEquals(2, catalog.authorizedSchemas(both).length())
    }

    @Test fun parallelActivationsStayIsolatedAcrossConversations() {
        val names = listOf("read_file", "write_file", "deliver_file", "nexo_control")
        val directory = InMemoryCapabilityDirectory(names.map { descriptor(it, EffectClass.READ) })
        val first = NexoLazyToolCatalog(directory, { true }, { true })
        val second = NexoLazyToolCatalog(directory, { it != "deliver_file" }, { true })
        val workers = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            repeat(100) {
                val calls = names.map { name ->
                    workers.submit<Boolean> {
                        first.execute("tool_activate", JSONObject().put("tool_id", name))!!.getBoolean("ok")
                    }
                }
                calls.forEach { assertTrue(it.get(10, java.util.concurrent.TimeUnit.SECONDS)) }
                assertEquals(names.toSet(), first.activeToolIds())
                assertTrue(second.activeToolIds().isEmpty())
            }
        } finally {
            workers.shutdownNow()
        }
    }
    @Test fun initialButlerSchemaIsUniqueAndDoesNotOverridePolicyOrExpiry() {
        val name = "nexo_control"
        val schema = JSONObject().put("type", "function").put("function",
            JSONObject().put("name", name).put("parameters", JSONObject()))
        var allowed = true
        var authorized = true
        var time = 10L
        val catalog = NexoLazyToolCatalog(InMemoryCapabilityDirectory(listOf(descriptor(name, EffectClass.HIGH_RISK))),
            toolAllowed = { allowed }, discoveryAllowed = { true },
            authorize = { if (authorized) CapabilityAuthorization.Allowed else CapabilityAuthorization.Denied("DENIED", "fixture") },
            additionalSchemas = JSONArray().put(schema), validUntil = 20L, now = { time }, initialToolIds = setOf(name))
        val native = JSONArray().put(schema)
        assertTrue(catalog.activeToolIds().isEmpty())
        assertEquals(1, catalog.localSchemas(native).length())
        assertEquals(1, catalog.localSchemas(JSONArray()).length())
        allowed = false
        assertEquals(0, catalog.localSchemas(native).length())
        allowed = true
        authorized = false
        assertEquals(0, catalog.localSchemas(native).length())
        authorized = true
        time = 20L
        assertEquals(0, catalog.localSchemas(native).length())
    }

    @Test fun aCommittedRunExtensionAllowsFreshActivationAfterTheOriginalDeadline() {
        var time = 10L
        var deadline = 20L
        val catalog = NexoLazyToolCatalog(InMemoryCapabilityDirectory(listOf(descriptor("read_file", EffectClass.READ))),
            toolAllowed = { true }, discoveryAllowed = { true }, validUntil = deadline, now = { time },
            validUntilProvider = { deadline })
        time = 21L
        assertFalse(catalog.enabled())
        deadline = 40L
        assertTrue(catalog.enabled())
        assertTrue(catalog.execute("tool_activate", JSONObject().put("tool_id", "read_file"))!!.getBoolean("ok"))
    }
    @Test fun fullCatalogCanReplaceOneActiveSchemaWithoutExpandingPermissions() {
        val catalog = NexoLazyToolCatalog(InMemoryCapabilityDirectory((0..17).map { descriptor("tool_$it", EffectClass.READ) }),
            toolAllowed = { it != "tool_17" }, discoveryAllowed = { true })
        repeat(16) { assertTrue(catalog.execute("tool_activate", JSONObject().put("tool_id", "tool_$it"))!!.getBoolean("ok")) }
        val full = catalog.execute("tool_activate", JSONObject().put("tool_id", "tool_16"))!!
        assertEquals("TOOL_ACTIVATION_LIMIT", full.getString("code"))
        assertEquals(16, full.getJSONArray("active_tool_ids").length())
        val denied = catalog.execute("tool_activate", JSONObject().put("tool_id", "tool_17").put("replace_tool_id", "tool_0"))!!
        assertFalse(denied.getBoolean("ok"))
        assertTrue("tool_0" in catalog.activeToolIds())
        assertTrue(catalog.execute("tool_activate", JSONObject().put("tool_id", "tool_16").put("replace_tool_id", "tool_0"))!!.getBoolean("ok"))
        assertEquals(16, catalog.activeToolIds().size)
        assertFalse("tool_0" in catalog.activeToolIds())
        assertTrue("tool_16" in catalog.activeToolIds())
    }

    @Test fun historyRestoresOnlyMatchedSuccessfulToolsUnderCurrentAuthorization() {
        val tools = listOf("read_file", "write_file", "delete_file", "list_files", "move_file")
            .map { descriptor(it, EffectClass.READ) }
        val catalog = NexoLazyToolCatalog(InMemoryCapabilityDirectory(tools),
            toolAllowed = { it != "write_file" }, discoveryAllowed = { true },
            builtinSchema = { id ->
                val catalog = JSONArray().also(AgentFileToolCatalog::appendTo)
                (0 until catalog.length()).asSequence()
                    .map { catalog.getJSONObject(it).getJSONObject("function") }
                    .single { it.getString("name") == id }.getJSONObject("parameters")
            },
            authorize = { if (it.id == "move_file") CapabilityAuthorization.Denied("REVOKED", "revoked")
                else CapabilityAuthorization.Allowed })
        fun pair(id: String, tool: String, args: String, result: String) = listOf(
            ConversationMessage("assistant", "", toolCallsJson = JSONArray().put(JSONObject()
                .put("id", id).put("type", "function").put("function", JSONObject()
                    .put("name", tool).put("arguments", args))).toString()),
            ConversationMessage("tool", result, toolCallId = id),
        )
        val history = pair("1", "tool_activate", """{"tool_id":"read_file"}""",
            """{"ok":true,"active":true,"tool_id":"read_file"}""") +
            pair("2", "write_file", "{}", """{"ok":true}""") +
            pair("3", "delete_file", "{}", """{"ok":false}""") +
            pair("4", "tool_activate", """{"tool_id":"delete_file"}""",
                """{"ok":true,"active":true,"tool_id":"list_files"}""") +
            pair("5", "move_file", "{}", """{"ok":true}""") +
            ConversationMessage("tool", """{"ok":true}""", toolCallId = "unmatched")
        catalog.restoreUsedTools(history)
        assertEquals(setOf("read_file"), catalog.activeToolIds())
        val described = catalog.execute("tool_describe", JSONObject().put("tool_id", "read_file"))!!
        assertEquals("object", described.getJSONObject("parameters").getString("type"))
    }

    @Test fun expiredAndRevokedActivationsDisappearBeforeTheNextSchemaRequest() {
        var time = 10L
        var permitted = true
        val catalog = NexoLazyToolCatalog(InMemoryCapabilityDirectory(listOf(readFile)),
            toolAllowed = { permitted }, discoveryAllowed = { true }, validUntil = 20, now = { time })
        val activated = catalog.execute("tool_activate", JSONObject().put("tool_id", "read_file"))!!
        assertEquals(20L, activated.getLong("expires_at"))
        permitted = false
        assertTrue(catalog.activeToolIds().isEmpty())
        permitted = true
        assertTrue(catalog.execute("tool_activate", JSONObject().put("tool_id", "read_file"))!!.getBoolean("ok"))
        time = 20
        assertTrue(catalog.activeToolIds().isEmpty())
        assertEquals(0, catalog.localSchemas(JSONArray()).length())
        assertEquals("GRANT_EXPIRED", catalog.execute("tool_activate", JSONObject().put("tool_id", "read_file"))!!.getString("code"))
    }

    @Test fun capabilityRevocationAlsoRemovesAnAlreadyActivatedSchema() {
        var allowed = true
        val catalog = NexoLazyToolCatalog(InMemoryCapabilityDirectory(listOf(readFile)), toolAllowed = { true },
            discoveryAllowed = { true }, authorize = {
                if (allowed) CapabilityAuthorization.Allowed else CapabilityAuthorization.Denied("REVOKED", "revoked")
            })
        assertTrue(catalog.execute("tool_activate", JSONObject().put("tool_id", "read_file"))!!.getBoolean("ok"))
        allowed = false
        assertTrue(catalog.activeToolIds().isEmpty())
    }

    @Test fun browserControlIsNotClassifiedAsReadOnly() {
        assertEquals(EffectClass.GUI_ACTION, NexoToolEffectClassifier.classify("browser_use"))
    }

    private val readFile = descriptor("read_file", EffectClass.READ)
    private val terminal = descriptor("terminal", EffectClass.HIGH_RISK)

    @Test
    fun searchDescribeAndActivationFollowTheRunPolicy() {
        val directory = InMemoryCapabilityDirectory(listOf(readFile, terminal))
        val catalog = NexoLazyToolCatalog(
            directory = directory,
            toolAllowed = { it == "read_file" },
            discoveryAllowed = { true },
        )
        val discovery = catalog.appendDiscoverySchemas(JSONArray())
        assertEquals(NexoToolDiscoveryCatalog.NAMES.size, discovery.length())

        val search = catalog.execute("tool_search", JSONObject().put("query", "file"))!!
        assertEquals("read_file", search.getJSONArray("tools").getJSONObject(0).getString("tool_id"))

        val blocked = catalog.execute("tool_activate", JSONObject().put("tool_id", "terminal"))!!
        assertFalse(blocked.getBoolean("ok"))
        assertEquals("TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY", blocked.getString("code"))

        val activated = catalog.execute("tool_activate", JSONObject().put("tool_id", "read_file"))!!
        assertTrue(activated.getBoolean("ok"))
        assertEquals(setOf("read_file"), catalog.activeToolIds())
    }

    @Test
    fun disabledDiscoveryDoesNotLeakControlTools() {
        val catalog = NexoLazyToolCatalog(
            directory = InMemoryCapabilityDirectory(listOf(readFile)),
            toolAllowed = { true },
            discoveryAllowed = { false },
        )
        assertEquals(0, catalog.appendDiscoverySchemas(JSONArray()).length())
        assertEquals("TOOL_DISCOVERY_DISABLED", catalog.execute("tool_search", JSONObject())!!.getString("code"))
    }

    @Test
    fun activationCannotBypassCapabilityAuthorization() {
        val catalog = NexoLazyToolCatalog(
            directory = InMemoryCapabilityDirectory(listOf(readFile)),
            toolAllowed = { true },
            discoveryAllowed = { true },
            authorize = {
                CapabilityAuthorization.Denied("LOCAL_CONFIRMATION_REQUIRED", "local approval required")
            },
        )
        val result = catalog.execute("tool_activate", JSONObject().put("tool_id", "read_file"))!!
        assertFalse(result.getBoolean("ok"))
        assertEquals("LOCAL_CONFIRMATION_REQUIRED", result.getString("code"))
        assertTrue(catalog.activeToolIds().isEmpty())
    }

    @Test
    fun externalSchemasBecomeVisibleOnlyAfterActivation() {
        val external = JSONArray().put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "memory_search")
                .put("description", "Search reviewed memory")
                .put("parameters", JSONObject().put("type", "object"))))
        val catalog = NexoLazyToolCatalog(
            directory = InMemoryCapabilityDirectory(emptyList()),
            toolAllowed = { true },
            discoveryAllowed = { true },
            additionalSchemas = external,
        )
        assertEquals(0, catalog.localSchemas(JSONArray()).length())
        val details = catalog.execute("tool_describe", JSONObject().put("tool_id", "memory_search"))!!
        assertTrue(details.toString(), details.getBoolean("available"))
        val result = catalog.execute("tool_activate", JSONObject().put("tool_id", "memory_search"))!!
        assertTrue(result.getBoolean("ok"))
        val schemas = catalog.localSchemas(JSONArray())
        assertEquals(1, schemas.length())
        assertEquals("memory_search", schemas.getJSONObject(0).getJSONObject("function").getString("name"))
    }

    @Test fun chineseTasksFindEnglishExternalToolsAndRespectRevocation() {
        fun schema(id: String, description: String) = JSONObject().put("type", "function").put("function",
            JSONObject().put("name", id).put("description", description).put("parameters", JSONObject()))
        val media = "mcp__studio__compressVideo"
        val sheet = "plugin__office__sortRows"
        val schemas = JSONArray().put(schema(media, "Reduce MP4 file size"))
            .put(schema("mcp__studio__inspectVideo", "Show video metadata"))
            .put(schema("mcp__studio__compressAudio", "Compress audio recordings"))
            .put(schema(sheet, "Sort spreadsheet rows by column"))
            .put(schema("plugin__office__viewSheet", "View spreadsheet cells"))
        val disabled = mutableSetOf<String>()
        val catalog = NexoLazyToolCatalog(InMemoryCapabilityDirectory(emptyList()), { it !in disabled },
            { true }, additionalSchemas = schemas)
        fun search(query: String): List<String> {
            val tools = catalog.execute("tool_search", JSONObject().put("query", query))!!.getJSONArray("tools")
            return List(tools.length()) { tools.getJSONObject(it).getString("tool_id") }
        }
        assertEquals(media, search("帮我压缩视频").firstOrNull())
        assertEquals(sheet, search("给表格按列排序").firstOrNull())
        val selection = JSONObject().put("tool_id", media)
        assertTrue(catalog.execute("tool_activate", selection)!!.getBoolean("ok"))
        disabled += media
        assertFalse(media in search("压缩视频"))
        assertFalse(media in catalog.activeToolIds())
        assertFalse(catalog.execute("tool_describe", selection)!!.getBoolean("ok"))
        assertFalse(catalog.execute("tool_activate", selection)!!.getBoolean("ok"))
    }

    @Test fun activatingPluginBundlesNexoControlAndBrowserUseWhenPermitted() {
        val catalog = NexoLazyToolCatalog(
            InMemoryCapabilityDirectory(
                listOf(
                    descriptor("plugin", EffectClass.HIGH_RISK),
                    descriptor("nexo_control", EffectClass.HIGH_RISK),
                    descriptor("browser_use", EffectClass.GUI_ACTION),
                ),
            ),
            toolAllowed = { true },
            discoveryAllowed = { true },
        )
        val result = catalog.execute("tool_activate", JSONObject().put("tool_id", "plugin"))!!
        assertTrue(result.getBoolean("ok"))
        val active = catalog.activeToolIds()
        assertTrue("plugin" in active)
        assertTrue("nexo_control" in active)
        assertTrue("browser_use" in active)
    }

    private fun descriptor(id: String, effect: EffectClass) = ToolDescriptor(
        id = id,
        namespace = id.substringBefore('_'),
        shortDescription = "$id description",
        modelDescription = "$id full description",
        inputSchemaRef = "nexo-tool://$id/input",
        effectClass = effect,
        replayPolicy = if (effect == EffectClass.READ) ReplayPolicy.AUTOMATIC else ReplayPolicy.REQUIRE_USER,
        timeoutMs = 30_000,
        hostKind = HostKind.NATIVE_ANDROID,
    )
}
