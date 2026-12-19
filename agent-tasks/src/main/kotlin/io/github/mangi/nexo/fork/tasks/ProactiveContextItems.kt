package io.github.mangi.nexo.fork.tasks

import org.json.JSONArray

object ProactiveContextItems {
    fun meetings(items: JSONArray, startMs: Long): List<UpcomingMeetingItem> {
        return buildList {
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                val title = obj.optString("title").trim()
                val time = obj.optLong("time", 0L)
                if (title.isBlank() || time <= startMs || obj.optInt("all_day", 0) == 1) continue
                add(
                    UpcomingMeetingItem(
                        id = "dmp-cal:${obj.optString("id", i.toString())}:$time",
                        title = title,
                        startAtMs = time,
                        location = obj.optString("location").trim(),
                    ),
                )
            }
        }
    }

    fun travels(startMs: Long, query: (String) -> JSONArray): List<UpcomingTravelItem> {
        val out = mutableListOf<UpcomingTravelItem>()
        listOf("flights" to "航班", "trains" to "列车").forEach { (sourceId, fallbackTitle) ->
            val items = query(sourceId)
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                val departAt = obj.optLong("time", 0L)
                if (departAt <= startMs) continue
                val number = obj.optString("number").trim()
                val title = obj.optString("title").trim().ifBlank { number.ifBlank { fallbackTitle } }
                out += UpcomingTravelItem(
                    id = "dmp-$sourceId:${obj.optString("id", i.toString())}:$departAt",
                    title = title,
                    number = number,
                    departAtMs = departAt,
                    origin = obj.optString("departure").trim(),
                    destination = obj.optString("arrival").trim(),
                )
            }
        }
        return out
    }

    fun bills(items: JSONArray): List<UpcomingBillItem> {
        return buildList {
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                val title = obj.optString("title").trim()
                val merchant = obj.optString("merchant").trim()
                val amount = obj.optString("amount").trim()
                val label = merchant.ifBlank { title }.ifBlank { continue }
                val time = obj.optLong("transaction_time", 0L).takeIf { it > 0L }
                add(
                    UpcomingBillItem(
                        id = "dmp-bill:${obj.optString("id", i.toString())}",
                        label = label,
                        amountText = if (amount.isNotBlank()) "¥$amount" else "",
                        dueAtMs = time,
                    ),
                )
            }
        }
    }
}
