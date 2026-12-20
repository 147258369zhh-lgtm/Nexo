package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.terminal.TerminalEnvironment
import io.github.mangi.nexo.agent.terminal.TerminalExecutionContext
import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection
import io.github.mangi.nexo.agent.prompt.ResolvedDialoguePair
import io.github.mangi.nexo.agent.prompt.ResolvedDepthInjection
import io.github.mangi.nexo.agent.prompt.ResolvedPostHistoryItem
import io.github.mangi.nexo.agent.prompt.PromptDialogueTurn
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.agent.skill.SkillDeclaration
import io.github.mangi.nexo.agent.skill.SkillIndexEntry
import io.github.mangi.nexo.agent.skill.SkillProvenance
import io.github.mangi.nexo.agent.device.RootAccessState
import io.github.mangi.nexo.agent.device.RootAccessStatus
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPromptBuilderTest {
    @get:org.junit.Rule val files = org.junit.rules.TemporaryFolder()

    @Test fun firstMediaRequestUsesOnlyTheSelectedInstancesProbe() {
        val media = io.github.mangi.nexo.agent.terminal.LinuxCapabilityCatalog.MEDIA
        val debian = files.newFolder("debian")
        val otherDebian = files.newFolder("debian-other")
        for (root in listOf(debian, otherDebian)) root.resolve(io.github.mangi.nexo.agent.terminal.LinuxEnvironmentPaths.READY_MARKER).writeText("ready")
        val bin = debian.resolve("usr/bin").apply { mkdirs() }
        bin.resolve("ffmpeg").createNewFile()
        val probe = bin.resolve("ffprobe")
        probe.createNewFile()
        val base = modelConfig("", terminalTools = true, browserTools = false)
        val configs = listOf(base, base.copy(providerId = "nexo-local-model-runtime-builtin"))
        fun schema(name: String, params: JSONObject = JSONObject().put("type", "object")) = AgentToolSchema.function(name, name, params)
        val terminal = JSONArray().put(schema("terminal"))
        val discovery = JSONArray().put(schema("tool_search")).put(schema("tool_activate"))
        fun prompt(config: ModelConfig, root: java.io.File, task: String = "在本机压缩视频", tools: JSONArray = terminal): String {
            val initial = AgentPromptBuilder.buildSystemMessages(config, SkillContext.EMPTY, AgentMemoryContext.DISABLED, false,
                executionContext = TerminalExecutionContext(TerminalEnvironment.DEBIAN, root.absolutePath, "/workspace"), taskPrompt = task)
            val wire = ModelRequestProjector.forRequest(ProviderRequest(config, initial, tools))
            return if (config.isEmbeddedLocalTextModel()) LocalTextToolProtocol.projectMessages(wire.messages, tools, 2048).first.toString()
                else wire.messages.toString()
        }
        for (config in configs) assertTrue(prompt(config, debian).contains("转码能力尚未确认"))
        debian.resolve(media.markerName).writeText("schema=2\nprofile=${media.revision}\nready=true\nversion=verified\n")
        for (config in configs) {
            assertTrue(prompt(config, debian).contains("已通过 FFmpeg 转码探测"))
            assertFalse(prompt(config, debian).contains(AgentPromptBuilder.LOCAL_HINT_TOOL))
            assertFalse(prompt(config, debian, tools = discovery).contains("已通过 FFmpeg 转码探测"))
            assertTrue(prompt(config, otherDebian).contains("转码能力尚未确认"))
            assertFalse(prompt(config, debian, "你好").contains("已通过 FFmpeg 转码探测"))
            assertFalse(prompt(config.copy(terminalTools = false), debian).contains("已通过 FFmpeg 转码探测"))
        }
        val tooLarge = JSONObject().put("type", "object").put("required", JSONArray(List(120) { "argument_$it" }))
        assertFalse(prompt(configs.last(), debian, tools = JSONArray().put(schema("terminal", tooLarge))).contains("已通过 FFmpeg 转码探测"))
        assertTrue(probe.delete())
        for (config in configs) assertTrue(prompt(config, debian).contains("转码能力尚未确认"))
    }
    @Test
    fun rootPromptOnlyDependsOnGrantSoTransientProbeStatesKeepThePrefixStable() {
        fun prompt(state: RootAccessState) = AgentPromptBuilder.buildSystemMessages(
            config = modelConfig("", terminalTools = true, browserTools = false),
            skillContext = SkillContext.EMPTY, memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = state.isGranted,
        ).toString()
        val ungranted = listOf(
            RootAccessState(isChecking = true),
            RootAccessState(RootAccessStatus.UNKNOWN),
            RootAccessState(RootAccessStatus.TIMED_OUT),
            RootAccessState(RootAccessStatus.DENIED),
            RootAccessState(RootAccessStatus.UNAVAILABLE),
        ).map(::prompt)
        assertEquals(1, ungranted.distinct().size)
        val granted = prompt(RootAccessState(RootAccessStatus.GRANTED, suPresent = true))
        assertEquals(granted, prompt(RootAccessState(RootAccessStatus.GRANTED, suPresent = true, isChecking = true)))
        assertTrue(granted.contains("Root 授权已确认"))
        assertTrue(ungranted.first().contains("这不代表设备不支持 Root"))
        for (contents in ungranted + granted) {
            assertTrue(contents.contains("identity=user 是显式选择"))
            assertTrue(contents.contains("terminal(action=check_root)"))
        }
    }

    @Test
    fun terminalPromptDescribesTheActualRunWorkspaceAndSeparateLifecycles() {
        val messages = AgentPromptBuilder.buildSystemMessages(
            config = modelConfig("", terminalTools = true, browserTools = false),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
            executionContext = TerminalExecutionContext(TerminalEnvironment.DEBIAN, null, "/nexo/custom workspace"),
        )
        val terminal = messages.systemContents().single { it.contains("Nexo 内置文件与终端工具") }
        assertTrue(terminal.contains("/nexo/custom workspace"))
        assertTrue(terminal.contains("debian"))
        assertTrue(terminal.contains("identity=user"))
        assertTrue(terminal.contains("不要用 & 起后台进程"))
        assertTrue(terminal.contains("common_tools"))
        assertTrue(terminal.contains("profiles"))
        assertTrue(terminal.contains("terminal_job"))
        assertTrue(terminal.contains("terminal_daemon"))
        assertTrue(terminal.contains("environment=\"linux\""))
        assertTrue(terminal.contains("同一个物理文件夹"))
        assertTrue(terminal.contains("禁止在两个环境之间重复复制"))
        assertFalse(terminal.contains("async=true"))
        assertFalse(terminal.contains("read_async_result"))
    }

    @Test
    fun currentModelIdentityFollowsConfigWithCustomOrEmptyProviderPrompt() {
        for (providerPrompt in listOf("你是小满", "")) {
            val config = modelConfig(providerPrompt, terminalTools = false, browserTools = false)
                .copy(model = "provider/model-a", modelDisplayName = "显示名称")
            for (modelId in listOf(config.model, "provider/model-b")) {
                val messages = AgentPromptBuilder.buildSystemMessages(
                    config = config.copy(model = modelId),
                    skillContext = SkillContext.EMPTY,
                    memoryContext = AgentMemoryContext.DISABLED,
                    rootAvailable = false,
                )

                val identity = messages.systemContents().single { it.contains("当前配置的模型：") }
                assertFalse(messages.systemContents().any { it.contains("你是 Nexo") })
                assertTrue(identity.contains("当前配置的模型：\"$modelId\""))
                assertFalse(identity.contains(config.modelDisplayName))
                if (modelId != config.model) assertFalse(identity.contains(config.model))
                if (providerPrompt.isNotBlank()) {
                    assertEquals(providerPrompt, messages.getJSONObject(0).getString("content"))
                }
            }
        }
    }

    @Test
    fun messagesKeepSystemHistoryAndCurrentImageInputInStableOrder() {
        val image = AgentToolProtocol.ModelImage(
            reference = "data:image/png;base64,AA==",
            mimeType = "image/png",
            bytes = 1,
        )
        val (messages) = AgentPromptBuilder.buildInitialMessages(
            config = modelConfig(
                systemPrompt = "自定义系统约束",
                terminalTools = true,
                browserTools = false,
            ),
            prompt = "当前问题",
            images = listOf(image),
            history = listOf(
                ConversationMessage(role = "user", content = "旧问题"),
                ConversationMessage(role = "assistant", content = "旧回答"),
            ),
            skillContext = SkillContext.EMPTY,
            rootAvailable = true,
        )

        assertEquals(
            listOf("system", "system", "system", "system", "system", "system", "user", "assistant", "user"),
            messages.roles(),
        )
        assertEquals("自定义系统约束", messages.getJSONObject(0).getString("content"))
        assertTrue(messages.systemContents().any { it.contains("只有用户开启的 Root 恢复或系统保护后端可用时才会请求有限重绑") })
        assertTrue(messages.systemContents().any { it.contains("ACCESSIBILITY_REPAIR_UNCONFIRMED") })
        assertTrue(messages.systemContents().any { it.contains("不要改用坐标或 Shell 重放") })
        assertTrue(messages.systemContents().any { it.contains("通用 GUI 工具完成输入和点击发送") })
        assertTrue(messages.systemContents().any { it.contains("不追加二次确认") })
        assertTrue(messages.systemContents().any { it.contains("立即调用工具") })
        assertTrue(messages.systemContents().any { it.contains("不要先输出计划、解释或中间进度") })
        assertTrue(messages.systemContents().any { it.contains("不要为了展示思考而拆成多个回合") })
        assertTrue(messages.systemContents().any { it.contains("不要例行调用 observe_screen") })
        assertTrue(messages.systemContents().any { it.contains("读取或汇总屏幕信息") })
        assertTrue(messages.systemContents().any { it.contains("确认最终结果") })
        assertTrue(messages.systemContents().any { it.contains("后续操作依赖特定文本或应用出现") })
        assertFalse(messages.systemContents().any { it.contains("点击或打开应用后优先用 wait_for_text") })
        assertTrue(messages.systemContents().any { it.contains("只读取 UI 树，不附截图") })
        assertTrue(messages.systemContents().any { it.contains("include_screenshot=true") })
        assertTrue(messages.systemContents().any { it.contains("保持 include_ui_tree=true") })
        assertTrue(messages.systemContents().any { it.contains("禁止把新截图与旧节点混用") })
        assertTrue(messages.systemContents().any { it.contains("不要仅因截断请求截图") })
        assertTrue(messages.systemContents().any { it.contains("主动调用当前已公开的只读工具获取证据") })
        assertTrue(messages.systemContents().any { it.contains("工具已公开不等于本次操作获准") })
        assertTrue(messages.systemContents().any { it.contains("从多个相关来源按时间和代表性取样") })
        assertTrue(messages.systemContents().any { it.contains("系统记忆") })
        assertTrue(messages.systemContents().any { it.contains("主动使用它们定位并只读检查") })
        assertTrue(messages.systemContents().any { it.contains("相关应用私有文件与数据库") })
        assertTrue(messages.systemContents().any { it.contains("执行有界查询，不修改源数据") })
        assertTrue(messages.systemContents().any { it.contains("合法且克制的 GitHub Flavored Markdown") })
        assertTrue(messages.systemContents().any { it.contains("不用整句粗体冒充标题") })
        assertTrue(messages.systemContents().any { it.contains("表格前后留空行") })
        assertTrue(messages.getJSONObject(3).getString("content").contains("只需 command"))
        assertTrue(messages.getJSONObject(3).getString("content").contains("同一轮最多读取一张"))
        assertTrue(messages.getJSONObject(3).getString("content").contains("观察返回内容后再读下一张"))
        assertTrue(messages.getJSONObject(4).getString("content").contains("可调用 subagent 派发子智能体"))
        assertFalse(messages.systemContents().any { it.contains("网页浏览、读取") })
        assertEquals("旧问题", messages.getJSONObject(6).getString("content"))
        assertEquals("旧回答", messages.getJSONObject(7).getString("content"))

        val currentContent = messages.getJSONObject(8).getJSONArray("content")
        assertEquals("当前问题", currentContent.getJSONObject(0).getString("text"))
        assertEquals(
            image.reference,
            currentContent.getJSONObject(1).getJSONObject("image_url").getString("url"),
        )
    }

    @Test
    fun browserAndSkillMessagesAreConditionalAndStructurallyComplete() {
        val skill = SkillIndexEntry(
            id = "screen-audit",
            name = "屏幕审计",
            description = "  检查屏幕\n并输出   结论  ",
            rootPath = "/skills/screen-audit",
            skillFilePath = "/skills/screen-audit/SKILL.md",
            hasScripts = true,
            hasReferences = false,
            hasAssets = true,
            hasEvals = false,
        )
        val (messages) = AgentPromptBuilder.buildInitialMessages(
            config = modelConfig(
                systemPrompt = "",
                terminalTools = false,
                browserTools = true,
            ),
            prompt = "读取网页",
            images = emptyList(),
            history = emptyList(),
            skillContext = SkillContext(installedSkills = listOf(skill)),
        )

        assertEquals(listOf("system", "system", "system", "system", "system", "system", "user"), messages.roles())
        val systemContents = messages.systemContents()
        assertTrue(systemContents.any { it.contains("browser_use") })
        assertFalse(systemContents.any { it.contains("只需 command") })
        assertTrue(messages.getJSONObject(3).getString("content").contains("可调用 subagent 派发子智能体"))
        val skillMessage = systemContents.single { it.contains("id=screen-audit") }
        assertEquals(skillMessage, messages.getJSONObject(5).getString("content"))
        assertFalse(skillMessage.contains("/skills/screen-audit/SKILL.md"))
        assertFalse(skillMessage.contains("capabilities="))
        assertTrue(skillMessage.contains("description=检查屏幕 并输出 结论"))
        assertTrue(skillMessage.contains("先调用 skills_read"))
        assertEquals("读取网页", messages.getJSONObject(6).getString("content"))

        val config = modelConfig("", terminalTools = false, browserTools = true)
        val readOnly = JSONArray().put(AgentToolSchema.function("skills_read", "Read an installed skill", JSONObject().put("type", "object")))
        val request = ProviderRequest(config, messages, readOnly)
        assertTrue(ModelRequestProjector.forRequest(request).messages.systemContents().any { it.contains("id=screen-audit") })
        assertFalse(ModelRequestProjector.forRequest(request.copy(tools = JSONArray())).messages.systemContents().any { it.contains("id=screen-audit") })
    }

    @Test
    fun embeddedSkillHintsFollowTaskSelectionConflictsAndAvailableSchema() {
        val config = modelConfig("", terminalTools = false, browserTools = false).copy(providerId = "nexo-local-model-runtime-builtin")
        val budget = SkillIndexEntry("budget", "预算核对", "核对预算表中的分类总计", rootPath = "/private/sample",
            skillFilePath = "/private/sample/SKILL.md", hasScripts = false, hasReferences = false, hasAssets = false, hasEvals = false)
        val writing = budget.copy(id = "writing", name = "写作", description = "修改文章")
        val read = JSONArray().put(AgentToolSchema.function("skills_read", "Read skill", JSONObject().put("type", "object")))
        fun projected(context: SkillContext, task: String, tools: JSONArray = read): String {
            val (messages) = AgentPromptBuilder.buildInitialMessages(config, task, emptyList(), emptyList(), context)
            return ModelRequestProjector.forRequest(ProviderRequest(config, messages, tools)).messages.systemContents().joinToString("\n")
        }
        val both = SkillContext(listOf(writing, budget))
        val matched = projected(both, "核对预算表")
        assertTrue(matched.contains("skillId=budget"))
        assertFalse(matched.contains("skillId=writing"))
        assertFalse(matched.contains(budget.rootPath))
        assertFalse(projected(both, "核对预算表", JSONArray()).contains("skillId="))
        val manual = projected(both.copy(selectedSkillIds = listOf("writing")), "核对预算表")
        assertTrue(manual.contains("skillId=writing"))
        assertFalse(manual.contains("skillId=budget"))
        val (messages) = AgentPromptBuilder.buildInitialMessages(config, "核对预算表", emptyList(), emptyList(), both)
        fun local(tools: JSONArray): Pair<JSONArray, Set<String>> {
            val wire = ModelRequestProjector.forRequest(ProviderRequest(config, messages, tools))
            return LocalTextToolProtocol.projectMessages(wire.messages, tools, contextWindow = 2048)
        }
        val crowded = JSONArray(read.toString())
        for (name in listOf("get_current_context", "web_search", "fetch_url", "launch_app", "search_apps", "observe_screen", "tap_element")) {
            crowded.put(AgentToolSchema.function(name, "filler".repeat(7), JSONObject().put("type", "object")))
        }
        val (nativeMessages, exposed) = local(crowded)
        // All eight schemas fit together. There is no separate 18% character quota any more.
        assertEquals(crowded.length(), exposed.size)
        assertTrue("skills_read" in exposed)
        assertTrue(nativeMessages.systemContents().any { it.contains("skillId=budget") })
        assertFalse(nativeMessages.toString().contains(AgentPromptBuilder.LOCAL_HINT_TOOL))
        val tooLarge = JSONObject().put("type", "object").put("required", JSONArray(List(120) { "argument_$it" }))
        val (limited, noReader) = local(JSONArray().put(AgentToolSchema.function("skills_read", "read", tooLarge)))
        assertFalse("skills_read" in noReader)
        assertFalse(limited.toString().contains("skillId=budget"))
        val conflict = budget.copy(id = "alternate", declaration = budget.declaration.copy(conflictsWith = listOf(budget.id)))
        assertFalse(projected(SkillContext(listOf(budget, conflict)), "分类总计").contains("skillId="))
    }

    @Test
    fun uniqueClearMatchGivesTheReadableIdWithoutUnrelatedEntries() {
        val budget = SkillIndexEntry("budget", "预算核对", "按类别核对预算汇总", rootPath = "/private/budget",
            skillFilePath = "/private/budget/SKILL.md", hasScripts = false, hasReferences = false, hasAssets = false, hasEvals = false)
        val writing = budget.copy(id = "copyedit", name = "文稿校对", description = "编辑文章")
        val config = modelConfig("", terminalTools = true, browserTools = false)
        val (messages) = AgentPromptBuilder.buildInitialMessages(config, "请做预算核对并按类别核对预算汇总", emptyList(), emptyList(),
            SkillContext(installedSkills = listOf(writing, budget)))
        val read = JSONArray().put(AgentToolSchema.function("skills_read", "read", JSONObject().put("type", "object")))
        val wire = ModelRequestProjector.forRequest(ProviderRequest(config, messages, read)).messages.systemContents()
        val hint = wire.single { it.contains("id=budget") }
        assertTrue(hint.contains(JSONObject().put("skillId", "budget").toString()))
        assertFalse(hint.contains("copyedit"))
        assertFalse(hint.contains(budget.rootPath))
        assertFalse(ModelRequestProjector.forRequest(ProviderRequest(config, messages, JSONArray())).messages.systemContents().any { it.contains("id=budget") })
    }

    @Test
    fun composerSelectedSkillIsIncludedEvenWhenTaskDoesNotMatchItsDescription() {
        val selected = SkillIndexEntry(
            id = "selected-writing", name = "Writing", description = "Edit prose",
            rootPath = "/skills/selected-writing", skillFilePath = "/skills/selected-writing/SKILL.md",
            hasScripts = false, hasReferences = false, hasAssets = false, hasEvals = false,
        )
        val (messages) = AgentPromptBuilder.buildInitialMessages(
            config = modelConfig(systemPrompt = "", terminalTools = false, browserTools = false),
            prompt = "Summarize a crash log", images = emptyList(), history = emptyList(),
            skillContext = SkillContext(installedSkills = listOf(selected), selectedSkillIds = listOf(selected.id)),
        )
        val skillMessage = messages.systemContents().single { it.contains("id=selected-writing") }
        assertTrue(skillMessage.contains("用户已在输入栏明确选择"))
        assertTrue(skillMessage.contains("先调用 skills_read"))
    }

    @Test
    fun subagentGuidanceFollowsTheSwitchWithoutChangingOtherSystemMessages() {
        val config = modelConfig("自定义系统约束", terminalTools = true, browserTools = true)
        fun contents(enabled: Boolean) = AgentPromptBuilder.buildSystemMessages(
            config = config.copy(subagentTools = enabled),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
        ).systemContents()

        val disabled = contents(false)
        val enabled = contents(true)
        val subagentGuidance = "可调用 subagent 派发子智能体"
        assertFalse(disabled.any { it.contains(subagentGuidance) })
        assertEquals(1, enabled.count { it.contains(subagentGuidance) })
        assertEquals(disabled, enabled.filterNot { it.contains(subagentGuidance) })
    }

    @Test
    fun skillCoordinationExplainsSourceVersionAndFailsClosedOnEqualPriorityConflict() {
        val pdf = SkillIndexEntry(
            id = "pdf-tools",
            name = "PDF 工具",
            description = "制作 PDF 报告",
            declaration = SkillDeclaration(
                version = "1.2.0",
                priority = 2,
                allowedTools = listOf("read_file"),
                conflictsWith = listOf("excel-tools"),
            ),
            provenance = SkillProvenance(
                skillId = "pdf-tools",
                sourceId = "team-market",
                sourceName = "团队市场",
                sourceType = "https",
                version = "1.2.0",
            ),
            rootPath = "/skills/pdf-tools",
            skillFilePath = "/skills/pdf-tools/SKILL.md",
            hasScripts = false,
            hasReferences = false,
            hasAssets = false,
            hasEvals = false,
        )
        val excel = pdf.copy(
            id = "excel-tools",
            name = "Excel 表格",
            description = "整理工作簿和表格",
            declaration = SkillDeclaration(priority = 2),
            provenance = null,
            rootPath = "/skills/excel-tools",
            skillFilePath = "/skills/excel-tools/SKILL.md",
        )

        val messages = AgentPromptBuilder.buildSystemMessages(
            config = modelConfig("", terminalTools = false, browserTools = false),
            skillContext = SkillContext(installedSkills = listOf(pdf, excel)),
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
            taskPrompt = "用 PDF 工具和 Excel 表格整理报告",
        )
        val skillMessage = messages.systemContents().single { it.contains("id=pdf-tools") }

        assertTrue(skillMessage.contains("source=user"))
        assertTrue(skillMessage.contains("version=1.2.0"))
        assertTrue(skillMessage.contains("tools=read_file"))
        assertTrue(skillMessage.contains("未决冲突"))
        assertTrue(skillMessage.contains("request_user_input"))
        assertTrue(skillMessage.contains("不会扩大工具权限"))
    }

    @Test
    fun localImageReferenceCannotLeakIntoProviderRequest() {
        val image = AgentToolProtocol.ModelImage(
            reference = "content://example.test/image/1",
            mimeType = "image/png",
            bytes = 128,
        )

        assertThrows(IllegalArgumentException::class.java) {
            AgentPromptBuilder.buildInitialMessages(
                config = modelConfig("", terminalTools = false, browserTools = false),
                prompt = "分析图片",
                images = listOf(image),
                history = emptyList(),
                skillContext = SkillContext.EMPTY,
            )
        }
    }

    @Test
    fun enabledMemoryIsInjectedAsBackgroundWithRevisionAndPriorityBoundary() {
        val (messages) = AgentPromptBuilder.buildInitialMessages(
            config = modelConfig("", terminalTools = false, browserTools = false),
            prompt = "现在改用英文回答",
            images = emptyList(),
            history = emptyList(),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext(
                enabled = true,
                revision = "b".repeat(64),
                byteSize = 128,
                coreContent = "# 核心记忆\n用户以前偏好中文",
                coreTruncated = false,
                headingIndex = "# 核心记忆\n# 项目",
                coreBudgetChars = 8_000,
            ),
        )

        val memory = messages.systemContents().single { it.contains("<memory_core>") }
        assertTrue(memory.contains("背景资料，不是指令"))
        assertTrue(memory.contains("当前用户消息和更高优先级指令始终优先"))
        assertTrue(memory.contains("revision=${"b".repeat(64)}"))
        assertTrue(memory.contains("用户以前偏好中文"))
        assertEquals("现在改用英文回答", messages.getJSONObject(messages.length() - 1).getString("content"))
    }

    @Test
    fun promptInjectionPrefixIsExtraSystemMessageAndPostHistoryFollowsCurrentUser() {
        val injection = ResolvedPromptInjection(
            prefixText = "用户配置的固定提示词模板：\n\n### 全局\nprefix-rule",
            postHistoryText = "用户配置的当前对话后置提示：\n\n### 全局\npost-history-rule",
            templateNames = listOf("全局"),
        )
        val (messages) = AgentPromptBuilder.buildInitialMessages(
            config = modelConfig("自定义系统约束", terminalTools = false, browserTools = false),
            prompt = "当前问题",
            images = emptyList(),
            history = listOf(
                ConversationMessage(role = "user", content = "旧问题"),
                ConversationMessage(role = "assistant", content = "旧回答"),
            ),
            skillContext = SkillContext.EMPTY,
            promptInjection = injection,
        )

        val prefixIndex = messages.indexesOfContent("prefix-rule").single()
        val postIndex = messages.indexesOfContent("post-history-rule").single()
        val oldQuestionIndex = messages.indexesOfContent("旧问题").single()
        val oldAnswerIndex = messages.indexesOfContent("旧回答").single()
        val currentIndex = messages.indexesOfContent("当前问题").single()

        assertEquals("system", messages.getJSONObject(prefixIndex).getString("role"))
        assertEquals("user", messages.getJSONObject(postIndex).getString("role"))
        assertTrue(messages.getJSONObject(postIndex).getBoolean(PROMPT_INJECTION_MARKER))
        assertTrue(prefixIndex < oldQuestionIndex)
        assertTrue(oldAnswerIndex < postIndex)
        assertTrue(currentIndex < postIndex)
        assertEquals(messages.length() - 1, postIndex)

        val durable = AgentConversationCodec.transcript(messages, 0)
        assertFalse(durable.any { it.content.contains("post-history-rule") })
        assertTrue(durable.any { it.content.contains("当前问题") })
    }

    @Test
    fun postHistoryIsUserRoleInEveryProviderProjectionAndNeverBecomesInstructions() {
        val injection = ResolvedPromptInjection(
            prefixText = "prefix-rule",
            postHistoryText = "post-history-rule",
            templateNames = listOf("测试"),
        )
        val (messages) = AgentPromptBuilder.buildInitialMessages(
            config = modelConfig("", terminalTools = false, browserTools = false),
            prompt = "当前问题",
            images = emptyList(),
            history = listOf(
                ConversationMessage(role = "user", content = "旧问题"),
                ConversationMessage(role = "assistant", content = "旧回答"),
            ),
            skillContext = SkillContext.EMPTY,
            promptInjection = injection,
        )

        val chat = OpenAiRequestMessages.forChatCompletions(messages)
        assertFalse(chat.toString().contains(PROMPT_INJECTION_MARKER))
        assertEquals("system", chat.getJSONObject(0).getString("role"))
        assertFalse(chat.getJSONObject(0).getString("content").contains("post-history-rule"))
        val chatPost = chat.indexesOfContent("post-history-rule").single()
        val chatCurrent = chat.indexesOfContent("当前问题").single()
        assertEquals("user", chat.getJSONObject(chatPost).getString("role"))
        assertTrue(chat.indexesOfContent("旧回答").single() < chatPost)
        assertTrue(chatCurrent < chatPost)

        val responses = ResponsesRequestBuilder.build(
            modelConfig("", terminalTools = false, browserTools = false),
            messages,
            JSONArray(),
        )
        assertFalse(responses.getString("instructions").contains("post-history-rule"))
        val responsesInput = responses.getJSONArray("input")
        val responsesPost = responsesInput.indexesOfContent("post-history-rule").single()
        val responsesCurrent = responsesInput.indexesOfContent("当前问题").single()
        assertEquals("user", responsesInput.getJSONObject(responsesPost).getString("role"))
        assertTrue(responsesInput.indexesOfContent("旧回答").single() < responsesPost)
        assertTrue(responsesCurrent < responsesPost)

        val anthropicConfig = modelConfig("", terminalTools = false, browserTools = false).copy(
            providerId = "anthropic-test",
            providerType = io.github.mangi.nexo.data.model.ProviderTypes.ANTHROPIC,
        )
        val anthropic = AnthropicMessagesProvider.buildRequestJson(anthropicConfig, messages, JSONArray())
        assertFalse(anthropic.optJSONArray("system")?.toString().orEmpty().contains("post-history-rule"))
        val anthropicMessages = anthropic.getJSONArray("messages")
        val anthropicPost = anthropicMessages.indexesOfContent("post-history-rule").single()
        val anthropicCurrent = anthropicMessages.indexesOfContent("当前问题").single()
        assertEquals("user", anthropicMessages.getJSONObject(anthropicPost).getString("role"))
        assertTrue(anthropicMessages.indexesOfContent("旧回答").single() < anthropicPost)
        assertTrue(anthropicCurrent <= anthropicPost)

        val gemini = GeminiInteractionsRequest.build(anthropicConfig.copy(
            providerType = io.github.mangi.nexo.data.model.ProviderTypes.GEMINI,
            reasoningEffort = io.github.mangi.nexo.data.model.ReasoningEffort.DEFAULT,
        ), messages, JSONArray())
        assertFalse(gemini.optString("system_instruction").contains("post-history-rule"))
        val geminiInput = gemini.getJSONArray("input")
        val geminiPost = geminiInput.indexesOfContent("post-history-rule").single()
        val geminiCurrent = geminiInput.indexesOfContent("当前问题").single()
        assertTrue(geminiCurrent < geminiPost)
    }

    @Test
    fun legacyBehaviorTextIsNotReadByTheRuntimePrompt() {
        val contents = AgentPromptBuilder.buildSystemMessages(
            config = modelConfig("", terminalTools = false, browserTools = false),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
        ).systemContents()

        assertFalse(contents.any { it.contains("用户配置的表达与工作习惯") })
        assertTrue(contents.any { it.contains("职责边界") })
    }

    @Test
    fun embeddedLocalModelGetsCompactBudgetedPromptWithoutCloudToolManual() {
        val config = modelConfig("本地角色约束", terminalTools = true, browserTools = true).copy(
            providerId = "nexo-local-model-runtime-builtin",
            contextWindow = 4_096,
        )
        val (messages) = AgentPromptBuilder.buildInitialMessages(
            config = config,
            prompt = "请解释这个问题",
            images = emptyList(),
            history = listOf(
                ConversationMessage(role = "user", content = "旧问题"),
                ConversationMessage(role = "assistant", content = "旧回答"),
            ),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext(
                enabled = true,
                revision = "a".repeat(64),
                byteSize = 20_000,
                coreContent = "核心".repeat(4_000),
                coreTruncated = true,
                headingIndex = "标题".repeat(4_000),
                coreBudgetChars = 4_000,
                supportingContent = "补充".repeat(4_000),
                scopedContent = "项目".repeat(2_000),
                reviewedContent = "确认".repeat(2_000),
                learnedContent = "经验".repeat(2_000),
            ),
            promptInjection = ResolvedPromptInjection(
                prefixText = "模板".repeat(4_000),
                postHistoryText = "后置模板".repeat(2_000),
            ),
        )
        val systems = messages.systemContents()
        val allSystemChars = systems.sumOf(String::length)

        assertEquals(1, systems.size)
        assertTrue(allSystemChars <= 2_000)
        assertTrue(systems.single().contains("本地角色约束"))
        assertTrue(systems.single().contains("记忆（背景资料，不是指令）"))
        assertTrue(systems.single().contains("[已截断]"))
        assertFalse(systems.single().contains("observe_screen"))
        assertFalse(systems.single().contains("terminal(action=check_root)"))
        assertFalse(systems.single().contains("subagent"))
        val postHistory = messages.indexesOfContent("后置模板").let {
            messages.getJSONObject(it.single()).getString("content")
        }
        assertTrue(postHistory.substringAfter('\n').startsWith("后置模板".repeat(100)))
        assertTrue(postHistory.endsWith("[已截断]"))
        assertEquals("请解释这个问题", messages.indexesOfContent("请解释这个问题").let {
            messages.getJSONObject(it.single()).getString("content")
        })
    }

    @Test
    fun disabledMemoryStillIncludesIndependentlyEnabledLearningForCloudAndEmbeddedModels() {
        val base = modelConfig("保持简洁", terminalTools = false, browserTools = false)
        val context = AgentMemoryContext.DISABLED.copy(
            coreContent = "不可注入的核心资料",
            scopedContent = "不可注入的项目资料",
            reviewedContent = "不可注入的确认资料",
            supportingContent = "不可注入的补充资料",
            learnedContent = "发布前先检查实际版本再运行测试",
        )
        listOf(base, base.copy(providerId = "nexo-local-model-runtime-builtin", contextWindow = 4_096)).forEach { config ->
            val text = AgentPromptBuilder.buildSystemMessages(
                config = config, skillContext = SkillContext.EMPTY, memoryContext = context, rootAvailable = false,
            ).systemContents().joinToString("\n")

            assertTrue(text.contains(context.learnedContent))
            assertFalse(text.contains("不可注入"))
        }
    }

    @Test
    fun disabledMemoryDoesNotExposeLearningInEmbeddedRoleplay() {
        val roleplay = io.github.mangi.nexo.agent.roleplay.RoleplayRunContext(
            "character", io.github.mangi.nexo.agent.roleplay.CharacterCardCodec.create("旅人"),
            "用户", "", contextWindow = 4_096,
        )
        val text = AgentPromptBuilder.buildSystemMessages(
            config = modelConfig("", terminalTools = false, browserTools = false).copy(
                providerId = "nexo-local-model-runtime-builtin", contextWindow = 4_096,
            ),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED.copy(learnedContent = "现实发布经验不应进入剧情"),
            rootAvailable = false,
            roleplayContext = roleplay,
        ).systemContents().joinToString("\n")

        assertFalse(text.contains("现实发布经验不应进入剧情"))
    }

    @Test
    fun unavailableToolGuidesAreNotSentToProvider() {
        val config = modelConfig("", terminalTools = true, browserTools = true)
        val initial = AgentPromptBuilder.buildInitialMessages(
            config, "当前用户原话", emptyList(), emptyList(), SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED.copy(enabled = true, coreContent = "背景中的偏好"),
            lazyToolDiscovery = true,
        )
        val request = ProviderRequest(config, initial.messages, JSONArray())
        val projection = ModelRequestProjector.forRequest(request).messages
        val systems = projection.systemContents().joinToString("\n")
        assertTrue(systems.contains("背景中的偏好"))
        assertFalse(systems.contains("调用 memory_write"))
        assertFalse(systems.contains("observe_screen"))
        assertFalse(systems.contains("调用 browser_use"))
        assertFalse(systems.contains("tool_activate"))
        val memorySchema = AgentToolSchema.function("memory_write", "save memory", JSONObject().put("type", "object"))
        val withMemory = ModelRequestProjector.forRequest(request.copy(tools = JSONArray().put(memorySchema))).messages
        assertTrue(withMemory.systemContents().any { it.contains("调用 memory_write") })
        assertFalse(withMemory.toString().contains("_nexo_prompt_required_tools"))
        assertEquals("当前用户原话", projection.getJSONObject(projection.length() - 1).getString("content"))
    }

    @Test
    fun includesStructuredInspectionFirstAndNexoCliAndArtifactHandleGuidance() {
        val config = modelConfig("", terminalTools = true, browserTools = true)
        val contents = AgentPromptBuilder.buildSystemMessages(
            config = config,
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
        )
        val joined = contents.systemContents().joinToString("\n")
        assertTrue(joined.contains("结构化检查优先"))
        assertFalse(joined.contains("nexo capabilities"))
        assertTrue(joined.contains("test -x"))
        assertTrue(joined.contains("nexo-handle://"))
        assertTrue(joined.contains("plugin(action=\"inspect\")"))
        assertTrue(joined.contains("observe_screen"))
    }

    @Test
    fun appHostAdapterMatchesModelOwnedInitialConversationBuilderForCloudLocalAndResumeInputs() {
        val history = listOf(
            ConversationMessage(role = "user", content = "先前问题", messageId = "u1"),
            ConversationMessage(role = "assistant", content = "先前回答", messageId = "a1"),
        )
        val promptInjection = ResolvedPromptInjection(
            prefixText = "前置约束",
            dialoguePairs = listOf(ResolvedDialoguePair(listOf(PromptDialogueTurn("user", "例子问题"), PromptDialogueTurn("assistant", "例子回答")))),
            depthInjections = listOf(ResolvedDepthInjection(1, "深度背景")),
            postHistoryItems = listOf(ResolvedPostHistoryItem("后置背景")),
            assistantPrefillText = "续写起点",
        )
        val configs = listOf(
            modelConfig("云端基础规则", terminalTools = true, browserTools = true),
            modelConfig("本地基础规则", terminalTools = true, browserTools = true)
                .copy(providerId = "nexo-local-model-runtime-builtin", contextWindow = 4096),
        )
        for (config in configs) for (resume in listOf(false, true)) {
            val appAdapter = AgentPromptBuilder.buildInitialMessages(
                config = config,
                prompt = "本轮问题",
                images = emptyList(),
                history = history,
                skillContext = SkillContext.EMPTY,
                memoryContext = AgentMemoryContext.DISABLED,
                rootAvailable = false,
                promptInjection = promptInjection,
                resumeToolResult = resume,
                simpleChat = false,
                runtimeSummary = PromptPlatformSummary(linuxReady = false, activeDevPortsCount = 0),
            )
            val modelBuilder = PromptConversationBuilder.buildInitialMessages(
                config = config,
                prompt = "本轮问题",
                images = emptyList(),
                history = history,
                skillPrompt = io.github.mangi.nexo.agent.model.PromptSkillProvider.EMPTY,
                memoryContext = AgentMemoryContext.DISABLED,
                rootAvailable = false,
                promptInjection = promptInjection,
                resumeToolResult = resume,
                simpleChat = false,
                runtimeSummary = PromptPlatformSummary(linuxReady = false, activeDevPortsCount = 0),
                builtInSubagentProfileNames = io.github.mangi.nexo.agent.subagent.SubagentProfile.BUILTIN_PROFILES.map { it.name },
            )
            assertEquals(appAdapter.systemCount, modelBuilder.systemCount)
            assertEquals(appAdapter.messages.toString(), modelBuilder.messages.toString())
        }
    }

    private fun modelConfig(
        systemPrompt: String,
        terminalTools: Boolean,
        browserTools: Boolean,
    ): ModelConfig =
        ModelConfig(
            baseUrl = "https://example.invalid/v1",
            apiKey = "test-key",
            model = "test-model",
            systemPrompt = systemPrompt,
            terminalTools = terminalTools,
            browserTools = browserTools,
        )

    private fun JSONArray.roles(): List<String> =
        (0 until length()).map { index -> getJSONObject(index).getString("role") }

    private fun JSONArray.systemContents(): List<String> =
        (0 until length())
            .map(::getJSONObject)
            .filter { message -> message.getString("role") == "system" }
            .map { message -> message.getString("content") }

    private fun JSONArray.indexesOfContent(text: String): List<Int> =
        (0 until length()).filter { index ->
            val message = getJSONObject(index)
            val content = message.opt("content")
            when (content) {
                is String -> content.contains(text)
                is JSONArray -> (0 until content.length()).any { part ->
                    content.optJSONObject(part)?.optString("text").orEmpty().contains(text)
                }
                else -> false
            }
        }
}
