package io.github.zhh_lgtm.nexo.ui.automation

import android.net.Uri
import org.json.JSONException
import org.json.JSONObject

data class BriefingMedia(val type: String, val uri: String, val title: String)
data class BriefingItem(val title: String, val snippet: String, val url: String, val media: List<BriefingMedia>)
data class BriefingTopic(val title: String, val fallback: String, val items: List<BriefingItem>)

internal fun briefingCounts(payload: String): List<Pair<String, Int>> {
    val data = try { JSONObject(payload) } catch (_: JSONException) { return emptyList() }
    return listOf(
        "会议" to data.optInt("meetingCount"),
        "出行" to data.optInt("travelCount"),
        "账单" to data.optInt("billCount"),
        "待处理" to data.optInt("pendingProposals"),
        "进行中" to data.optInt("activeTasks"),
    ).filter { it.second > 0 }
}

fun parseBriefingTopics(payload: String): List<BriefingTopic> {
    val root = try { JSONObject(payload) } catch (_: JSONException) { return emptyList() }
    val topics = root.optJSONArray("topicBriefings") ?: return emptyList()
    return (0 until topics.length()).mapNotNull topicLoop@ { index ->
        val topic = topics.optJSONObject(index) ?: return@topicLoop null
        val items = topic.optJSONArray("items")
        BriefingTopic(topic.optString("topic"), topic.optString("fallbackNote"),
            (0 until (items?.length() ?: 0)).mapNotNull itemLoop@ { itemIndex ->
                val item = items?.optJSONObject(itemIndex) ?: return@itemLoop null
                val media = item.optJSONArray("media")
                BriefingItem(item.optString("title"), item.optString("snippet"), item.optString("url"),
                    (0 until (media?.length() ?: 0)).mapNotNull mediaLoop@ { mediaIndex ->
                        val ref = media?.optJSONObject(mediaIndex) ?: return@mediaLoop null
                        BriefingMedia(ref.optString("type"), ref.optString("uri"), ref.optString("title"))
                    })
            })
    }
}

internal fun isBriefingShare(value: String, packageName: String): Boolean {
    val uri = Uri.parse(value)
    return uri.scheme == "content" && uri.authority == "$packageName.files" &&
        uri.pathSegments.firstOrNull() == "workspace_share" && uri.pathSegments.size == 2 &&
        uri.pathSegments.last().let { it !in setOf(".", "..") && '/' !in it && '\\' !in it }
}

fun isSafeBriefingWebUrl(value: String): Boolean {
    val uri = Uri.parse(value)
    return uri.scheme?.lowercase() in listOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null
}

/** Remove the generated textual topic section when its structured counterpart is available. */
fun briefingBodyWithoutDuplicateTopics(body: String, payload: String): String {
    val topics = parseBriefingTopics(payload)
    if (topics.isEmpty()) return body
    val section = buildString {
        appendLine("### 自定义关注主题（${topics.size} 项）")
        topics.forEach { topic ->
            appendLine("**${topic.title}**")
            if (topic.items.isEmpty()) {
                appendLine("- ${topic.fallback.ifBlank { "离线或暂未获取到最新联网摘要，可稍后在对话中继续检索" }}")
            } else {
                topic.items.forEach { item ->
                    val detail = if (item.snippet.isNotBlank()) "：${item.snippet}" else ""
                    appendLine("- ${item.title}$detail")
                }
            }
        }
    }.trimEnd()
    return body.replace(section, "").replace(Regex("\\n{3,}"), "\n\n").trim()
}
