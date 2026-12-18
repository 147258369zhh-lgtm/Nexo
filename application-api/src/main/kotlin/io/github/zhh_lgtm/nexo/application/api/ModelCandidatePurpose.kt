package io.github.zhh_lgtm.nexo.application.api

import kotlinx.serialization.Serializable

/** Purpose constraint shared by persisted model candidates and Agent model routing. */
@Serializable
enum class ModelCandidatePurpose {
    ALL,
    CHAT,
    MEETING,
    AUTOMATION,
    AUXILIARY,
    COMPACTION,
    SUBAGENT,
}
