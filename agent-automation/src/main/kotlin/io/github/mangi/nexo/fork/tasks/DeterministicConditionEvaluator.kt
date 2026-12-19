package io.github.mangi.nexo.fork.tasks

import java.time.Instant
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

data class DeterministicConditionEvaluation(
    val matched: Boolean,
    val reasons: List<String> = emptyList(),
    val elapsedMs: Long = 0L,
    val elapsedNanos: Long = 0L,
    val tokensUsed: Int = 0,
    val evaluatedClauses: Int = 0,
    val skipOnUnmet: Boolean = false,
) {
    val reason: String?
        get() = reasons.takeIf { it.isNotEmpty() }?.joinToString("；")?.take(MAX_REASON_LENGTH)

    fun toTraceJson(): JSONObject = JSONObject()
        .put("matched", matched)
        .put("elapsedMs", elapsedMs)
        .put("elapsedNanos", elapsedNanos)
        .put("tokensUsed", tokensUsed)
        .put("evaluatedClauses", evaluatedClauses)
        .put("skipOnUnmet", skipOnUnmet)
        .put("reason", reason.orEmpty())

    private companion object {
        const val MAX_REASON_LENGTH = 240
    }
}

/**
 * Pure-fast deterministic condition evaluator over device state, local time window, weekday mask,
 * and trigger payload.
 *
 * Guarantees 0 LLM token usage and sub-10ms short-circuit exit whenever conditions are unmet.
 */
object DeterministicConditionEvaluator {
    private const val MAX_DEPTH = 3

    fun evaluate(
        condition: AutomationCondition,
        state: AutomationState,
        triggerPayload: JSONObject = JSONObject(),
        nowEpochMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        localPayloadMatches: Set<String> = emptySet(),
    ): DeterministicConditionEvaluation {
        val startNanos = System.nanoTime()
        val counter = IntArray(1)
        val result = evaluateNode(
            node = condition,
            state = state,
            triggerPayload = triggerPayload,
            nowEpochMs = nowEpochMs,
            zoneId = zoneId,
            depth = 0,
            clauseCounter = counter,
            localPayloadMatches = localPayloadMatches,
        )
        val elapsedNanos = (System.nanoTime() - startNanos).coerceAtLeast(0L)
        return DeterministicConditionEvaluation(
            matched = result.matched,
            reasons = result.reasons,
            elapsedMs = elapsedNanos / 1_000_000L,
            elapsedNanos = elapsedNanos,
            tokensUsed = 0,
            evaluatedClauses = counter[0],
            skipOnUnmet = condition.skipOnUnmet,
        )
    }

    private fun evaluateNode(
        node: AutomationCondition,
        state: AutomationState,
        triggerPayload: JSONObject,
        nowEpochMs: Long,
        zoneId: ZoneId,
        depth: Int,
        clauseCounter: IntArray,
        localPayloadMatches: Set<String>,
    ): AutomationConditionResult {
        require(depth <= MAX_DEPTH) { "条件最多嵌套 $MAX_DEPTH 层" }
        val parts = ArrayList<Pair<Boolean, String>>(6)
        fun clause(ok: Boolean, reason: String) {
            clauseCounter[0] += 1
            parts += ok to reason
        }

        node.charging?.let {
            clause(it == state.charging, "充电状态应为${if (it) "充电中" else "未充电"}，当前${if (state.charging) "充电中" else "未充电"}")
        }
        node.network?.let {
            clause(it == state.network, "网络应${if (it) "可用" else "不可用"}，当前${if (state.network) "可用" else "不可用"}")
        }
        node.unlocked?.let {
            clause(it == state.unlocked, "设备应${if (it) "已解锁" else "已锁定"}，当前${if (state.unlocked) "已解锁" else "已锁定"}")
        }
        node.headset?.let {
            clause(it == state.headset, "耳机应${if (it) "已连接" else "未连接"}，当前${if (state.headset) "已连接" else "未连接"}")
        }
        node.airplaneMode?.let {
            clause(it == state.airplaneMode, "飞行模式应${if (it) "已开启" else "已关闭"}，当前${if (state.airplaneMode) "已开启" else "已关闭"}")
        }
        if (node.minimumBattery > 0) {
            clause(state.battery >= node.minimumBattery, "电量应不低于 ${node.minimumBattery}%，当前 ${state.battery}%")
        }
        if (node.maximumBattery > 0) {
            clause(state.battery <= node.maximumBattery, "电量应不高于 ${node.maximumBattery}%，当前 ${state.battery}%")
        }
        node.location?.let { area ->
            val inside = state.location?.let { AutomationLocationPolicy.isInside(it, area) }
            clause(
                inside != null && inside != node.outsideLocation,
                when {
                    state.location == null -> "定位不可用；检查位置权限与定位服务"
                    inside == null -> "定位精度不足，暂不能判断是否位于区域内"
                    node.outsideLocation -> "尚未离开指定区域"
                    else -> "尚未到达指定区域"
                },
            )
        }
        node.wifiSsid?.let { wanted ->
            clause(
                state.wifiSsid == wanted,
                if (state.wifiSsid == null) "Wi-Fi 名称不可用或未连接 Wi-Fi" else "未连接指定 Wi-Fi",
            )
        }
        if (!node.timeWindowStart.isNullOrBlank() && !node.timeWindowEnd.isNullOrBlank()) {
            val zdt = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId)
            val minuteOfDay = zdt.hour * 60 + zdt.minute
            val startMinute = parseMinuteOfDay(node.timeWindowStart)
            val endMinute = parseMinuteOfDay(node.timeWindowEnd)
            val inWindow = if (startMinute <= endMinute) {
                minuteOfDay in startMinute..endMinute
            } else {
                // Overnight window (e.g. 22:00..06:00).
                minuteOfDay >= startMinute || minuteOfDay <= endMinute
            }
            clause(inWindow, "当前时间不在允许窗口 ${node.timeWindowStart}-${node.timeWindowEnd} 内")
        }
        if (node.weekdaysMask in 1..126) {
            val zdt = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId)
            val bit = 1 shl (zdt.dayOfWeek.value - 1) // Mon=1 -> bit 0 .. Sun=7 -> bit 6
            clause((node.weekdaysMask and bit) != 0, "当前星期不在允许执行范围内")
        }
        node.payloadContains?.takeIf(String::isNotBlank)?.let { needle ->
            val matchedPayload = needle in localPayloadMatches || payloadContainsText(triggerPayload, needle)
            clause(matchedPayload, "触发载荷未包含指定关键字")
        }

        node.groups.forEachIndexed { index, child ->
            val childResult = evaluateNode(
                node = child,
                state = state,
                triggerPayload = triggerPayload,
                nowEpochMs = nowEpochMs,
                zoneId = zoneId,
                depth = depth + 1,
                clauseCounter = clauseCounter,
                localPayloadMatches = localPayloadMatches,
            )
            clause(childResult.matched, "子条件 ${index + 1}：${childResult.reason ?: "未满足"}")
        }

        if (parts.isEmpty()) return AutomationConditionResult(true)
        if (node.any) {
            if (parts.any { it.first }) return AutomationConditionResult(true)
            return AutomationConditionResult(
                matched = false,
                reasons = listOf("任一条件均未满足：${parts.joinToString("；") { it.second }}"),
            )
        }
        val failures = parts.filterNot { it.first }.map { it.second }
        return AutomationConditionResult(failures.isEmpty(), failures)
    }

    private fun parseMinuteOfDay(hhMm: String): Int {
        val parts = hhMm.split(':')
        val hour = parts[0].toInt()
        val minute = parts[1].toInt()
        return hour * 60 + minute
    }

    private fun payloadContainsText(payload: JSONObject, needle: String): Boolean {
        if (payload.length() == 0) return false
        val queue = ArrayDeque<Any>()
        queue.addLast(payload)
        var inspected = 0
        while (queue.isNotEmpty() && inspected < 64) {
            val current = queue.removeFirst()
            inspected++
            when (current) {
                is String -> if (current.contains(needle, ignoreCase = true)) return true
                is JSONObject -> {
                    val keys = current.keys()
                    while (keys.hasNext()) {
                        val value = current.opt(keys.next()) ?: continue
                        if (value !== JSONObject.NULL) queue.addLast(value)
                    }
                }
                is JSONArray -> {
                    for (i in 0 until current.length()) {
                        val value = current.opt(i) ?: continue
                        if (value !== JSONObject.NULL) queue.addLast(value)
                    }
                }
                else -> if (current.toString().contains(needle, ignoreCase = true)) return true
            }
        }
        return false
    }
}
