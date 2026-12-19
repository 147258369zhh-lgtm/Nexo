package io.github.mangi.nexo.agent.tool

import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import io.github.mangi.nexo.agent.phone.PhoneOperation
import io.github.mangi.nexo.core.AgentLogger
import java.util.Calendar
import java.util.Locale
import org.json.JSONObject

internal class DeviceClockActions(
    private val context: Context,
    private val logger: AgentLogger,
    private val foregroundAction: (String, () -> JSONObject) -> JSONObject,
) {
    fun setAlarm(args: JSONObject): String {
        val hour = PhoneOperation.integer(args, "hour", 0, 23).toInt()
        val minute = PhoneOperation.integer(args, "minute", 0, 59).toInt()
        val intent =
            Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                .putExtra(AlarmClock.EXTRA_VIBRATE, PhoneOperation.boolean(args, "vibrate", true))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        PhoneOperation.text(args, "label", max = 100)?.trim()?.takeIf(String::isNotBlank)?.let {
            intent.putExtra(AlarmClock.EXTRA_MESSAGE, it)
        }
        val repeatDays = args.optJSONArray("repeat_days")
        if (args.has("repeat_days") && repeatDays == null)
            PhoneOperation.error("INVALID_ARGUMENT", "repeat_days 必须是数组")
        if (repeatDays != null && repeatDays.length() > 0) {
            intent.putIntegerArrayListExtra(
                AlarmClock.EXTRA_DAYS,
                ArrayList(
                    (0 until repeatDays.length()).map { index ->
                        (repeatDays.opt(index) as? String)?.toCalendarDay()
                            ?: PhoneOperation.error("INVALID_ARGUMENT", "不支持的重复日期")
                    }
                ),
            )
        }
        return startClockIntent(
                directIntent = intent,
                fallbackAction = AlarmClock.ACTION_SHOW_ALARMS,
                tool = "set_alarm",
            )
            .put("hour", hour)
            .put("minute", minute)
            .toString()
    }

    fun setTimer(args: JSONObject): String {
        val seconds = PhoneOperation.integer(args, "duration_seconds", 1, 86400).toInt()
        val intent =
            Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        PhoneOperation.text(args, "label", max = 100)?.trim()?.takeIf(String::isNotBlank)?.let {
            intent.putExtra(AlarmClock.EXTRA_MESSAGE, it)
        }
        return startClockIntent(
                directIntent = intent,
                fallbackAction = AlarmClock.ACTION_SHOW_TIMERS,
                tool = "set_timer",
            )
            .put("duration_seconds", seconds)
            .toString()
    }

    private fun startClockIntent(
        directIntent: Intent,
        fallbackAction: String,
        tool: String,
    ): JSONObject = foregroundAction(tool) {
        dispatchClockIntent(directIntent, fallbackAction, tool)
    }

    private fun dispatchClockIntent(
        directIntent: Intent,
        fallbackAction: String,
        tool: String,
    ): JSONObject {
        val packageManager = context.packageManager
        val preferred = Intent(directIntent).setPackage(COLOROS_CLOCK_PACKAGE)
        val direct =
            when {
                preferred.resolveActivity(packageManager) != null -> preferred
                directIntent.resolveActivity(packageManager) != null -> directIntent
                else -> null
            }
        if (direct != null && runCatching { context.startActivity(direct) }.isSuccess) {
            logger.info("Agent direct tool action=$tool outcome=dispatched")
            return JSONObject()
                .put("ok", true)
                .put("tool", tool)
                .put("mode", "direct")
                .put("status", "dispatched")
                .put("verified", false)
        }

        val fallback =
            Intent(fallbackAction)
                .setPackage(COLOROS_CLOCK_PACKAGE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .takeIf { it.resolveActivity(packageManager) != null }
                ?: packageManager
                    .getLaunchIntentForPackage(COLOROS_CLOCK_PACKAGE)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (fallback != null && runCatching { context.startActivity(fallback) }.isSuccess) {
            return JSONObject()
                .put("ok", false)
                .put("code", "DIRECT_CLOCK_ACTION_FAILED")
                .put("message", "系统未确认直接创建，已打开时钟页面，请让用户完成确认")
                .put("tool", tool)
                .put("mode", "ui_fallback")
        }
        return PhoneOperation.failure("CLOCK_UNAVAILABLE", "没有可处理该请求的时钟应用")
    }

    private fun String.toCalendarDay(): Int =
        when (lowercase(Locale.ROOT)) {
            "sun" -> Calendar.SUNDAY
            "mon" -> Calendar.MONDAY
            "tue" -> Calendar.TUESDAY
            "wed" -> Calendar.WEDNESDAY
            "thu" -> Calendar.THURSDAY
            "fri" -> Calendar.FRIDAY
            "sat" -> Calendar.SATURDAY
            else -> PhoneOperation.error("INVALID_ARGUMENT", "不支持的重复日期")
        }

    private companion object {
        const val COLOROS_CLOCK_PACKAGE = "com.coloros.alarmclock"
    }
}
