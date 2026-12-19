package io.github.mangi.nexo.fork.learning

data class LearningProposalInput(
    val kind: LearningKind,
    val title: String,
    val content: String,
    val evidence: String = "",
    val sourceRef: String = "manual",
    val scope: String = "global",
)
