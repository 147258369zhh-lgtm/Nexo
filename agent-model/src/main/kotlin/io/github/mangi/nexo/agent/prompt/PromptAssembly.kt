package io.github.mangi.nexo.agent.prompt

import android.os.Build
import io.github.mangi.nexo.agent.roleplay.CharacterCard
import io.github.mangi.nexo.agent.roleplay.CharacterMacros
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import org.json.JSONObject

/** Resolution input is the same frozen role card used by the actual model request. */
data class PromptMacroContext(
    val card: CharacterCard? = null,
    val userName: String = "用户",
    val userDescription: String = "",
) {
    fun expand(text: String, model: String, original: String): String {
        val currentTime = LocalTime.now().format(TIME_FORMATTER)
        val device = currentDeviceName()
        val common = text
            .replace(MODEL_MACRO) { model }
            .replace(TIME_MACRO) { currentTime }
            .replace(DEVICE_MACRO) { device }
        return if (card != null) CharacterMacros.expand(common, card, userName, userDescription, original)
        else common
            .replace(USER_MACRO) { userName }
            .replace(DATE_MACRO) { LocalDate.now().toString() }
            .replace(ORIGINAL_MACRO) { original }
            .let { value ->
                if (userDescription.isNotBlank()) value.replace(PERSONA_MACRO) { userDescription } else value
            }
    }

    companion object {
        private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
        private val MODEL_MACRO = Regex("\\{\\{\\s*model\\s*\\}\\}", RegexOption.IGNORE_CASE)
        private val TIME_MACRO = Regex("\\{\\{\\s*time\\s*\\}\\}", RegexOption.IGNORE_CASE)
        private val DEVICE_MACRO = Regex("\\{\\{\\s*device\\s*\\}\\}", RegexOption.IGNORE_CASE)
        private val USER_MACRO = Regex("\\{\\{\\s*user\\s*\\}\\}|<USER>", RegexOption.IGNORE_CASE)
        private val DATE_MACRO = Regex("\\{\\{\\s*date\\s*\\}\\}", RegexOption.IGNORE_CASE)
        private val ORIGINAL_MACRO = Regex("\\{\\{\\s*original\\s*\\}\\}", RegexOption.IGNORE_CASE)
        private val PERSONA_MACRO = Regex("\\{\\{\\s*persona\\s*\\}\\}", RegexOption.IGNORE_CASE)

        internal fun currentDeviceName(): String = runCatching {
            val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
            val model = Build.MODEL?.trim().orEmpty()
            when {
                manufacturer.isBlank() && model.isBlank() -> "Android"
                manufacturer.isBlank() -> model
                model.isBlank() -> manufacturer
                model.startsWith(manufacturer, ignoreCase = true) -> model
                else -> "$manufacturer $model"
            }
        }.getOrDefault("Android")
    }
}

data class PromptFragmentTrace(
    val templateId: String,
    val templateName: String,
    val blockId: String,
    val title: String,
    val source: String,
    val scope: String,
    val position: PromptBlockPosition,
    val inheritance: PromptInheritance,
    val status: String,
    val content: String = "",
    val sourceCharacters: Int = content.length,
    val rawMode: Boolean = false,
    val depth: Int = PromptBlock.DEFAULT_DEPTH,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("template_id", templateId).put("template", templateName).put("block_id", blockId)
        .put("title", title).put("source", source).put("scope", scope).put("position", position.wireValue)
        .put("inheritance", inheritance.name).put("status", status).put("content", content)
        .put("source_chars", sourceCharacters)
        .apply { if (position == PromptBlockPosition.HISTORY_DEPTH) put("depth", depth) }
}
