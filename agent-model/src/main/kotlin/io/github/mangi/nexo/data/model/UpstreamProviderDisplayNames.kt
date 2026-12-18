package io.github.mangi.nexo.data.model

object UpstreamProviderDisplayNames {
    fun format(raw: String?): String? {
        val id = raw?.trim()?.lowercase().orEmpty()
        if (id.isBlank() || id == "magpie" || id == "system" || id == "openai-compatible") return null
        return when (id) {
            "workbuddy" -> "WorkBuddy 国内"
            "workbuddy-ai" -> "WorkBuddy 国际"
            "trae-cn" -> "TRAE CN"
            "trae" -> "TRAE"
            "qoder-cn" -> "Qoder 国内"
            "qoder" -> "Qoder"
            "qwenwork" -> "千问办公"
            "mimo-app", "mimo" -> "小米 MiMo"
            "zcode" -> "智谱 ZCode"
            "codex" -> "Codex"
            "claude" -> "Claude"
            "gemini" -> "Gemini"
            "copilot" -> "Copilot"
            "antigravity" -> "Antigravity"
            "kimi" -> "Kimi"
            "kiro" -> "Kiro"
            "qwen" -> "Qwen"
            "deepseek" -> "DeepSeek"
            "minimax" -> "MiniMax"
            "zhipu", "glm" -> "智谱"
            "moonshot" -> "Moonshot"
            "openrouter" -> "OpenRouter"
            "cursor" -> "Cursor"
            "windsurf" -> "Windsurf"
            "codebuddy" -> "CodeBuddy"
            "iflow" -> "iFlow"
            "stepfun" -> "阶跃星辰"
            else -> raw?.trim()?.takeIf { it.isNotBlank() }
        }
    }
}
