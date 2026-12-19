package io.github.mangi.nexo.fork.learning

data class LearningEvidenceView(
    val id: String,
    val sourceRef: String,
    val excerpt: String,
    val observedAt: Long,
)

data class LearningCandidateView(
    val id: String,
    val kind: LearningKind,
    val title: String,
    val content: String,
    val status: LearningStatus,
    val confidence: Double,
    val sourceRef: String,
    val createdAt: Long,
    val updatedAt: Long,
    val promotedRuleId: String?,
    val evidence: List<LearningEvidenceView>,
    val conflicts: List<LearningConflictView> = emptyList(),
    val reviewSummary: String = "",
    val scope: String = "global",
)

data class LearningConflictView(val id: String, val title: String, val content: String, val version: Int)

data class LearningRuleVersionView(
    val id: String,
    val version: Int,
    val content: String,
    val reason: String,
    val createdAt: Long,
    val sourceRef: String = "",
)

data class LearningRuleView(
    val id: String,
    val kind: LearningKind,
    val title: String,
    val content: String,
    val currentVersion: Int,
    val active: Boolean,
    val pinned: Boolean,
    val versions: List<LearningRuleVersionView>,
    val scope: String = "global",
)

data class LearningSnapshot(
    val candidates: List<LearningCandidateView>,
    val rules: List<LearningRuleView>,
)

sealed interface LearningProposalResult {
    data class Created(val candidate: LearningCandidateView) : LearningProposalResult
    data class Existing(val candidate: LearningCandidateView) : LearningProposalResult
    data object BlockedByPolicy : LearningProposalResult
    data object Empty : LearningProposalResult
}

sealed interface LearningMutationResult {
    data class Success(val snapshot: LearningSnapshot) : LearningMutationResult
    data class Rejected(val reason: String) : LearningMutationResult
}
