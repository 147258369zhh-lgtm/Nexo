package io.github.mangi.nexo.agent.workflow

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import org.json.JSONArray
import org.json.JSONObject

data class NotebookAutoResult(val summary: String, val reminders: List<String>) {
    fun encode(revision: Long) = "$revision\n" + JSONObject().put("summary", summary).put("reminders", JSONArray(reminders)).toString()

    companion object {
        fun decode(raw: String): NotebookAutoResult? = runCatching {
            val data = JSONObject(raw.substringAfter('\n'))
            val items = data.getJSONArray("reminders")
            NotebookAutoResult(data.getString("summary"), List(items.length()) { items.getString(it) })
        }.getOrNull()
    }
}

data class NotebookAutoPlan(val summary: String, val archive: Boolean, val reminders: List<String>, val folder: String? = null) {
    companion object {
        fun parse(text: String, source: String): NotebookAutoPlan {
            val data = JSONObject(text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
            val summary = data.getString("summary").trim().take(1200)
            val archive = data.getBoolean("archive")
            val reminders = data.optJSONArray("reminders")
            val quotes = if (reminders == null) emptyList() else (0 until minOf(reminders.length(), 5)).mapNotNull { i ->
                reminders.optString(i).trim().takeIf { it.length in 3..180 && source.contains(it) && ExplicitReminder.containsMatchIn(it) }
            }.distinct()
            return NotebookAutoPlan(summary, archive, quotes, data.opt("folder").let { it as? String }?.trim()?.takeIf { it.length in 1..80 })
        }
    }
}

/** Only literal, unambiguous reminder times can become active tasks. */
private val ExplicitReminder = Regex("提醒我|提醒自己|设置提醒|设个提醒|(?i:remind me)")
private val ReminderNegation = Regex("不要|不用|无需|不必|取消|(?i:do not remind|don.t remind)")
private val AbsoluteDate = Regex("(?<!\\d)(\\d{4})[-/年](\\d{1,2})[-/月](\\d{1,2})(?:日|号)?")
private val RelativeDate = Regex("今天|明天|后天")
private val ReminderClock = Regex("(?:(凌晨|上午|中午|下午|傍晚|晚上)\\s*)?(?<!\\d)(\\d{1,2})(?:[:：](\\d{2})|[点時时](?:(\\d{1,2})分?|半)?)")

private const val CHINESE_CLOCK_DIGITS = "零一二三四五六七八九"
private val ChineseClock = Regex("([零一二两三四五六七八九十]{1,3})(?=[点時时])")
private val ChineseMinute = Regex("([零一二两三四五六七八九十]{1,3})(?=分)")

private fun normalizeChineseReminderClock(quote: String): String {
    fun convert(value: String): String {
        val digits = value.replace('两', '二')
        fun digit(char: Char) = CHINESE_CLOCK_DIGITS.indexOf(char)
        if ('十' !in digits) return when (digits.length) {
            1 -> digit(digits[0]).toString()
            2 -> if (digits[0] == '零') digit(digits[1]).toString() else value
            else -> value
        }
        if (digits.count { it == '十' } != 1) return value
        val parts = digits.split('十')
        if (parts.any { it.length > 1 }) return value
        return ((parts[0].firstOrNull()?.let(::digit) ?: 1) * 10 + (parts[1].firstOrNull()?.let(::digit) ?: 0)).toString()
    }
    return ChineseMinute.replace(ChineseClock.replace(quote) { convert(it.value) }) { convert(it.value) }
}

private val QuotedText = Regex("[“”「」『』`]")

/** A reminder must occupy a complete clause in the source, so the model cannot omit words such as “不要”. */
fun notebookReminderClause(source: String, quote: String): Boolean =
    !QuotedText.containsMatchIn(quote) && source.lineSequence().flatMap { it.split('。', '；', ';', '！', '？').asSequence() }
        .any { it.trim().trimEnd('。', '；', ';', '！', '？') == quote.trim().trimEnd('。', '；', ';', '！', '？') }

fun notebookReminderTime(quote: String, createdAt: Long, now: ZonedDateTime): Long? {
    if (!ExplicitReminder.containsMatchIn(quote) || ReminderNegation.containsMatchIn(quote)) return null
    val absolute = AbsoluteDate.findAll(quote).toList()
    val relative = RelativeDate.findAll(quote).toList()
    if (absolute.size + relative.size != 1) return null
    return runCatching {
        val base = Instant.ofEpochMilli(createdAt).atZone(now.zone).toLocalDate()
        val date = absolute.singleOrNull()?.let { LocalDate.of(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt()) }
            ?: base.plusDays(when (relative.single().value) { "明天" -> 1; "后天" -> 2; else -> 0 })
        val clocks = ReminderClock.findAll(normalizeChineseReminderClock(quote)).toList()
        val clock = clocks.singleOrNull() ?: return null
        var hour = clock.groupValues[2].toInt()
        val dayPart = clock.groupValues[1]
        val colonMinute = clock.groupValues[3].toIntOrNull()
        if (dayPart in setOf("上午", "凌晨") && hour > 12) return null
        if (dayPart in setOf("中午", "下午", "傍晚", "晚上") && hour == 0) return null
        // A bare “8点” could mean morning or evening; explicit 24h notation or a day part disambiguates.
        if (dayPart.isEmpty() && colonMinute == null && hour in 1..12) return null
        if (dayPart in setOf("中午", "下午", "傍晚", "晚上") && hour in 1..11) hour += 12
        if (dayPart == "凌晨" && hour == 12) hour = 0
        val minute = colonMinute ?: clock.groupValues[4].toIntOrNull() ?: if (clock.value.endsWith("半")) 30 else 0
        val local = date.atTime(LocalTime.of(hour, minute))
        val offset = now.zone.rules.getValidOffsets(local).singleOrNull() ?: return null
        local.toInstant(offset).toEpochMilli().takeIf { it > now.toInstant().toEpochMilli() }
    }.getOrNull()
}

const val NOTEBOOK_AUTO_BATCH = 5
