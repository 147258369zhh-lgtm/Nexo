package io.github.mangi.nexo.agent.memory

import org.json.JSONObject

/** Converts notification history into bounded, non-OTP signals without reading the history outside collection. */
class EpisodicNotificationSource(
    private val search: (ageHours: Int, limit: Int) -> String,
    private val isOtp: (String, String, String) -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
) : EpisodicSignalSource {
    private val ownPackages = setOf("io.github.zhh_lgtm.nexo", "io.github.mangi.nexo", "android", "com.android.systemui")

    override suspend fun collect(fromMs: Long, toMs: Long): List<EpisodicSignal> =
        episodicResult {
            val nowMs = clock()
            val ageHours = (((nowMs - fromMs).coerceAtLeast(3_600_000L) + 3_599_999L) / 3_600_000L)
                .toInt()
                .coerceIn(1, 168)
            val raw = search(ageHours, 60)
            val items = JSONObject(raw).optJSONArray("items") ?: return@episodicResult emptyList()
            buildList {
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    val postedAt = obj.optLong("posted_at", 0L)
                    if (postedAt !in fromMs..toMs) continue
                    val pkg = obj.optString("package_name").trim()
                    if (pkg.isEmpty() || pkg in ownPackages) continue
                    val title = obj.optString("title").trim()
                    val text = obj.optString("text").trim()
                    val subText = obj.optString("sub_text").trim()
                    if (isOtp(title, text, subText)) continue
                    val body = listOf(text, subText).filter(String::isNotBlank).joinToString(" ").take(240)
                    if (title.isBlank() && body.isBlank()) continue
                    add(
                        EpisodicSignal(
                            id = "notif:$pkg:$postedAt:${(title + body).hashCode()}",
                            category = EpisodicSignalCategory.NOTIFICATION_DIGEST,
                            timestampMs = postedAt,
                            title = title.ifBlank { pkg }.take(80),
                            text = body,
                            tags = listOf("通知"),
                            sourceLabel = pkg,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
}
