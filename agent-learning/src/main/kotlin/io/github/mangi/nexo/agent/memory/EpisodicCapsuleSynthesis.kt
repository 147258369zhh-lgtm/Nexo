package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import io.github.zhh_lgtm.nexo.memory.MemoryEntityExtractor
import io.github.zhh_lgtm.nexo.memory.MemoryGraphTriple
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class EpisodicDraft(
    val capsule: EpisodicCapsule,
    val evidence: String,
    val triples: List<MemoryGraphTriple>,
)

data class EpisodicSynthesisPlan(val drafts: List<EpisodicDraft>, val redactedCount: Int)

class EpisodicCapsuleSynthesis(private val zoneId: ZoneId) {
    fun plan(rawSignals: List<EpisodicSignal>): EpisodicSynthesisPlan {
        val grouped = rawSignals.groupBy { signal ->
            val dateIso = Instant.ofEpochMilli(signal.timestampMs).atZone(zoneId).toLocalDate().toString()
            dateIso to signal.category
        }

        var redactedCount = 0
        val drafts = mutableListOf<EpisodicDraft>()
        for ((groupKey, groupSignals) in grouped.entries.sortedBy { it.key.first }) {
            val (dateIso, category) = groupKey
            val sortedSignals = groupSignals.sortedWith(compareBy<EpisodicSignal> { it.timestampMs }.thenBy { it.id })
            val sanitizedItems = mutableListOf<SanitizedSignal>()
            var groupHadRedaction = false
            for (sig in sortedSignals) {
                val rTitle = EpisodicPiiRedactor.redact(sig.title)
                val rText = EpisodicPiiRedactor.redact(sig.text)
                fun cleanLabels(values: List<String>): List<String> = values.mapNotNull { label ->
                    val result = EpisodicPiiRedactor.redact(label)
                    if (result.redacted) groupHadRedaction = true
                    result.text.takeIf {
                        !result.redacted && !it.startsWith("[") && MemoryAutomationPolicy.allowed(it) &&
                            !MemoryAutomationPolicy.sensitive(it) && !MemoryAutomationPolicy.attemptsContextOverride(it)
                    }
                }
                if (rTitle.redacted || rText.redacted) groupHadRedaction = true
                val combined = listOf(rTitle.text, rText.text).filter(String::isNotBlank).joinToString("：")
                if (hasMeaningfulSubstance(combined) &&
                    MemoryAutomationPolicy.allowed(combined) &&
                    !MemoryAutomationPolicy.sensitive(combined) &&
                    !MemoryAutomationPolicy.attemptsContextOverride(combined)
                ) {
                    sanitizedItems += SanitizedSignal(
                        sig.id, sig.timestampMs, rTitle.text, rText.text, combined,
                        cleanLabels(sig.entities), cleanLabels(sig.tags),
                    )
                }
            }
            if (groupHadRedaction) redactedCount++
            if (sanitizedItems.isEmpty()) continue

            val capsuleKey = buildCapsuleKey(dateIso, category, sanitizedItems)

            val rangeStart = sanitizedItems.minOf { it.timestampMs }
            val rangeEnd = sanitizedItems.maxOf { it.timestampMs }
            val startHm = formatHm(rangeStart)
            val endHm = formatHm(rangeEnd)
            val entities = collectEntities(sanitizedItems)
            val tags = collectTags(category, sanitizedItems)
            val headline = sanitizedItems.first().title.ifBlank { sanitizedItems.first().text }.take(28)
            val topic = sanitizeMemoryForStorage("[$dateIso] ${category.labelZh}·$headline", 100)
            val bullets = sanitizedItems.take(MAX_SIGNALS_PER_CAPSULE).joinToString("；") { item ->
                "${formatHm(item.timestampMs)} ${item.combined.take(120)}"
            }
            val summary = sanitizeMemoryForStorage(
                buildString {
                    append("[").append(dateIso).append(" ").append(startHm).append("-").append(endHm).append("] ")
                    append(bullets)
                    if (tags.isNotEmpty()) append(" | 标签：").append(tags.joinToString("、"))
                    if (entities.isNotEmpty()) append(" | 实体：").append(entities.joinToString("、"))
                },
                1000,
            )
            val evidence = sanitizeMemoryForStorage(
                "[range36:${rangeStart.toString(36)}..${rangeEnd.toString(36)}][count:${sanitizedItems.size}][cat:${category.wire}] " +
                    sanitizedItems.take(3).joinToString(" / ") { it.combined.take(90) },
                560,
            )
            val triples = buildGraphTriples(dateIso, category, entities, tags)
            drafts += EpisodicDraft(
                capsule = EpisodicCapsule(
                    capsuleKey, dateIso, category, topic, summary, entities, tags,
                    rangeStart, rangeEnd, sanitizedItems.size,
                ),
                evidence = evidence,
                triples = triples,
            )
        }
        return EpisodicSynthesisPlan(drafts, redactedCount)
    }

    private data class SanitizedSignal(
        val id: String,
        val timestampMs: Long,
        val title: String,
        val text: String,
        val combined: String,
        val entities: List<String>,
        val tags: List<String>,
    )

    private fun buildCapsuleKey(dateIso: String, category: EpisodicSignalCategory, items: List<SanitizedSignal>): String {
        val canonical = items.joinToString("\n") { "${it.id}|${it.timestampMs}|${MemoryAutomationPolicy.dedupKey(it.combined)}" }
        val hash = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "$CAPSULE_KEY_PREFIX$dateIso:${category.wire}:k${hash.substring(0, 8)}x${hash.substring(8, 16)}"
    }

    private fun collectEntities(items: List<SanitizedSignal>): List<String> = buildList {
        items.forEach { item ->
            item.entities.filter { it.length >= 2 }.forEach(::add)
            MemoryEntityExtractor.extract(item.title, item.text, AgentMemoryScope.GLOBAL.key).forEach { t ->
                if (t.targetType != "project" && t.target.length >= 2) add(t.target)
            }
        }
    }.distinct().take(12)

    private fun collectTags(category: EpisodicSignalCategory, items: List<SanitizedSignal>): List<String> = buildList {
        add(category.labelZh)
        items.flatMap { it.tags }.filter { it.isNotBlank() }.forEach(::add)
    }.distinct().take(8)

    private fun buildGraphTriples(dateIso: String, category: EpisodicSignalCategory, entities: List<String>, tags: List<String>): List<MemoryGraphTriple> =
        buildList {
            entities.take(8).forEach { ent ->
                add(MemoryGraphTriple(source = dateIso, sourceType = "date", relation = "发生", target = ent, targetType = "entity", weight = 0.9))
                add(MemoryGraphTriple(source = category.labelZh, sourceType = "topic", relation = "关联", target = ent, targetType = "entity", weight = 0.75))
            }
            tags.filterNot { it == category.labelZh }.take(4).forEach { tag ->
                add(MemoryGraphTriple(source = dateIso, sourceType = "date", relation = "标签", target = tag, targetType = "tag", weight = 0.65))
            }
        }

    private fun hasMeaningfulSubstance(text: String): Boolean {
        val stripped = text.replace(MASK_STRIP_PATTERN, "").replace(Regex("[\\s\\p{P}]+"), "")
        return stripped.length >= 4
    }

    private fun formatHm(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(zoneId).format(HM_FORMATTER)

    companion object {
        const val CAPSULE_KEY_PREFIX = "episodic:"
        private const val MAX_SIGNALS_PER_CAPSULE = 12
        private val HM_FORMATTER = DateTimeFormatter.ofPattern("HH:mm")
        private val MASK_STRIP_PATTERN = Regex("""\[(?:已脱敏|银行卡已脱敏|证件号已脱敏|手机号已脱敏|邮箱已脱敏)]""")
    }
}
