package io.github.mangi.nexo.agent.model

/** Formats the platform capability facts into the stable system-prompt section. */
object PlatformCapabilityPrompt {
        val base = "\nNexo 平台内置能力总览：会话子智能体并发协作（subagent，长会话与复杂多步骤任务积极分担）、多模态云创作（cloud_media 生图/修图/生视频/生音乐）、" +
            "Ubuntu Linux 终端与共享 /workspace（本地 Web 开发端口约定 127.0.0.1:18000-18999，NEXO_OPENAI_BASE_URL 代理，命令以实际自检清单为准）、" +
            "Plugin 2.0 微应用/Live Space、内置多标签页浏览器、统一能力总线连接器（MCP/邮箱/云盘/OpenAPI）、Tailscale 组网、远程开发（SSH/WebDAV）、主动提醒与定时自动化，以及 A2A 跨端协作。" +
            "按需发现模式初始仅暴露核心工具，遇到需要核查、创作、检索或执行的问题时应主动调用已有工具或通过 tool_search 查清可用能力再作答，切勿误判为不支持。"

    fun render(summary: PromptPlatformSummary): String = base + live(summary)

    fun live(summary: PromptPlatformSummary): String {
        val liveStatus = buildList {
            summary.linuxReady?.let { add("Linux=${if (it) "就绪" else "未安装"}") }
            add("活跃开发端口=${summary.activeDevPortsCount}")
            add("已装微应用=${summary.installedMiniAppsCount}")
            add("MCP=${summary.mcpServersCount}")
            if (summary.mcpIndex.isNotEmpty()) add("MCP 工具索引=" + summary.mcpIndex.joinToString(","))
        }.joinToString("，")
        val mediaHint = buildList {
            if (summary.imageModelsSummary.isNotEmpty()) add("生图模型=[${summary.imageModelsSummary.joinToString("；")}]")
            if (summary.videoModelsSummary.isNotEmpty()) add("视频模型=[${summary.videoModelsSummary.joinToString("；")}]")
            if (summary.musicModelsSummary.isNotEmpty()) add("音乐模型=[${summary.musicModelsSummary.joinToString("；")}]")
        }
        val mediaNotice = if (mediaHint.isEmpty()) "" else {
            " 已接入多模态创作模型：${mediaHint.joinToString("，")}。" +
                "当用户要求画图/修图/生成视频/生成音乐时，直接调用 cloud_media（传入对应 provider_id 与 model/model_id）立即执行，不要说无法生成或让用户再去确认配置。"
        }
        return "当前运行态：$liveStatus。$mediaNotice"
    }

}
