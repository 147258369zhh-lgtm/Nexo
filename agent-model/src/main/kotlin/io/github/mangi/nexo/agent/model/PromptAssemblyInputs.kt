package io.github.mangi.nexo.agent.model

import org.json.JSONObject

interface PromptRoleplayContext {
    fun personaMessage(): JSONObject
}

interface PromptExecutionContext {
    val linuxReady: Boolean
    fun mediaToolDescription(): String
    fun description(rootAvailable: Boolean): String
}

interface PromptSkillProvider {
    val hasInstalledSkills: Boolean
    fun compactTaskMessage(task: String): JSONObject?
    fun systemMessage(task: String): JSONObject?

    companion object {
        val EMPTY = object : PromptSkillProvider {
            override val hasInstalledSkills = false
            override fun compactTaskMessage(task: String): JSONObject? = null
            override fun systemMessage(task: String): JSONObject? = null
        }
    }
}
