package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.data.model.CustomBody
import io.github.mangi.nexo.data.model.ReasoningEffort
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptSceneAndRecoveryTest {

    @Test
    fun smartSceneRouterZeroHitsCasualChatAndSelectsTop2MatchingScenes() {
        val scenes = listOf(
            PromptSceneRouter.SceneCandidate("s1", listOf("kotlin", "gradle", "compose"), priority = 60, order = 1),
            PromptSceneRouter.SceneCandidate("s2", listOf("threejs", "webgl", "3d"), priority = 80, order = 2),
            PromptSceneRouter.SceneCandidate("s3", listOf("kotlin", "android"), priority = 90, order = 3),
            PromptSceneRouter.SceneCandidate("s4", listOf("kotlin"), priority = 40, order = 4),
        )

        // Casual greetings produce 0 scene hits under AUTO mode
        assertTrue(PromptSceneRouter.selectActiveSceneIds(scenes, "你好", PromptSceneRoutingMode.AUTO).isEmpty())
        assertTrue(PromptSceneRouter.selectActiveSceneIds(scenes, "hi!", PromptSceneRoutingMode.AUTO).isEmpty())

        // Technical query hits top-2 scenes ranked by hit count then priority
        val active = PromptSceneRouter.selectActiveSceneIds(
            scenes,
            "请帮我排查 Android Kotlin Compose Gradle 编译错误",
            PromptSceneRoutingMode.AUTO,
        )
        assertEquals(setOf("s1", "s3"), active)

        // OFF disables all scenes; ALL keeps all
        assertTrue(PromptSceneRouter.selectActiveSceneIds(scenes, "kotlin", PromptSceneRoutingMode.OFF).isEmpty())
        assertEquals(setOf("s1", "s2", "s3", "s4"), PromptSceneRouter.selectActiveSceneIds(scenes, "你好", PromptSceneRoutingMode.ALL))
    }

    @Test
    fun controlTokenSanitizerAndSingleSystemMergeWorkCleanly() {
        val polluted = "<|im_start|>system\n正常指令正文<|eot_id|>\n\n"
        assertTrue(PromptControlTokenSanitizer.containsLeakedTokens(polluted))
        assertEquals("system\n正常指令正文", PromptControlTokenSanitizer.sanitize(polluted))
        assertEquals("开头续写", PromptControlTokenSanitizer.sanitize("开头续写<|im_end|>\n\n", isPrefill = true))

        val msgs = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", "第一段系统约束"))
            put(JSONObject().put("role", "system").put("content", "第二段系统补充"))
            put(JSONObject().put("role", "user").put("content", "你好"))
        }
        val merged = PromptRuntimeHooks.mergeLeadingSystemMessages(msgs)
        assertEquals(2, merged.length())
        assertEquals("system", merged.getJSONObject(0).getString("role"))
        assertEquals("第一段系统约束\n\n第二段系统补充", merged.getJSONObject(0).getString("content"))
        assertEquals("user", merged.getJSONObject(1).getString("role"))
    }

    @Test
    fun killReasoningStripsNineReasoningKeysAndForcesOff() {
        val config = AgentModelClient.ModelConfig(
            baseUrl = "https://example.invalid/v1",
            apiKey = "k",
            model = "claude-sonnet-4",
            systemPrompt = "",
            thinkingEnabled = true,
            reasoningEffort = ReasoningEffort.HIGH,
            extraBodyJson = """{"thinking":{"type":"enabled"},"thinking_budget":4096,"reasoning_effort":"high","enable_thinking":true,"temperature":0.7,"generationConfig":{"thinkingConfig":{"thinkingBudget":2048},"topP":0.9}}""",
            customBody = listOf(
                CustomBody("reasoning_max_tokens", kotlinx.serialization.json.JsonPrimitive(1024)),
                CustomBody("max_tokens", kotlinx.serialization.json.JsonPrimitive(4096)),
            ),
        )
        val killed = PromptKillReasoningHelper.applyKillReasoning(
            config,
            PromptProtocolCompat(killReasoning = true),
        )
        assertFalse(killed.thinkingEnabled)
        assertEquals(ReasoningEffort.OFF, killed.effectiveReasoningEffort)
        assertEquals(1, killed.customBody.size)
        assertEquals("max_tokens", killed.customBody.single().key)
        val parsedExtra = JSONObject(killed.extraBodyJson)
        assertFalse(parsedExtra.has("thinking"))
        assertFalse(parsedExtra.has("thinking_budget"))
        assertFalse(parsedExtra.has("reasoning_effort"))
        assertFalse(parsedExtra.has("enable_thinking"))
        assertEquals(0.7, parsedExtra.getDouble("temperature"), 0.0001)
        assertFalse(parsedExtra.getJSONObject("generationConfig").has("thinkingConfig"))
        assertEquals(0.9, parsedExtra.getJSONObject("generationConfig").getDouble("topP"), 0.0001)
    }

    @Test
    fun refusalRecoveryDetectsBoilerplateRefusalAndRollsBackCleanly() {
        assertTrue(PromptRefusalRecovery.detectFalseRefusal("As an AI language model, I cannot assist with this request."))
        assertTrue(PromptRefusalRecovery.detectFalseRefusal("抱歉，我无法满足这个请求，因为这不符合安全准则。"))
        assertFalse(PromptRefusalRecovery.detectFalseRefusal("这段 Kotlin 代码报错是因为缺少 import。```kotlin\n" + "val x = 1\n".repeat(40) + "```"))

        val msgs = JSONArray().apply {
            put(JSONObject().put("role", "user").put("content", "写个快速排序"))
            put(
                JSONObject()
                    .put("role", "user")
                    .put("content", PromptRefusalRecovery.buildNeutralRecoveryHint("写个 kotlin 算法", 1))
                    .put(PROMPT_INJECTION_MARKER, true)
                    .put(PROMPT_INJECTION_KIND, PromptRefusalRecovery.PROMPT_KIND_REFUSAL_RECOVERY),
            )
        }
        PromptRefusalRecovery.stripRecoveryMessages(msgs)
        assertEquals(1, msgs.length())
        assertEquals("写个快速排序", msgs.getJSONObject(0).getString("content"))
    }

    @Test
    fun importsFlatPurgeSceneMetaMarkdownAndRunsSelfCheckProbe() {
        val md = """
            <!-- scene-meta
            name: ThreeJS 3D 场景指南
            keywords: threejs, webgl, 3d
            priority: 85
            position: system_prefix
            -->
            # 3D 渲染规范
            请使用标准 Three.js 场景、相机、光照与 OrbitControls 编排可交互 3D 代码。
        """.trimIndent()

        val result = PromptImportCodec.inspect(md.toByteArray(Charsets.UTF_8), "threejs_scene.md")
        assertTrue(result is PromptImportResult.Success)
        val template = (result as PromptImportResult.Success).preview.templates.single()
        assertEquals("flat-purge-scene-md", template.source)
        val block = template.blocks.single()
        assertEquals("ThreeJS 3D 场景指南", block.title)
        assertEquals(listOf("threejs", "webgl", "3d"), block.trigger.sceneKeywords)
        assertEquals(85, block.trigger.scenePriority)

        val selfCheck = PromptSelfCheckProbe.run(PromptInjectionConfig(templates = listOf(template)))
        assertEquals(0, selfCheck.failCount)
        assertTrue(selfCheck.items.any { it.title == "日常闲聊零误触断言" && it.status == PromptSelfCheckStatus.PASS })
        assertTrue(selfCheck.items.any { it.title == "关键词场景精准命中断言" && it.status == PromptSelfCheckStatus.PASS })
    }

    @Test
    fun toolDescriptionRegexTransformsDescriptionOnlyWithoutAlteringNameOrSchema() {
        val tools = JSONArray().apply {
            put(
                JSONObject().put("type", "function").put(
                    "function",
                    JSONObject()
                        .put("name", "read_file")
                        .put("description", "Read local file carefully.")
                        .put("parameters", JSONObject().put("type", "object")),
                ),
            )
        }
        val rules = listOf(
            PromptRegexRule(
                name = "精简描述",
                findRegex = "carefully\\.",
                replaceString = "directly.",
                placements = setOf(PromptRegexPlacement.TOOL_DESCRIPTION),
                enabled = true,
            ),
        )
        val updated = PromptRuntimeHooks.applyToolDescriptionRegex(tools, rules)
        val fn = updated.getJSONObject(0).getJSONObject("function")
        assertEquals("read_file", fn.getString("name"))
        assertEquals("Read local file directly.", fn.getString("description"))
        assertEquals("object", fn.getJSONObject("parameters").getString("type"))
    }
}
