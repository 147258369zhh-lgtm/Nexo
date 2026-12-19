package io.github.mangi.nexo.fork.projects

/** Stable subject types that can own a project context. */
object ProjectSubjectType {
    const val CONVERSATION = "conversation"
    const val MEETING = "meeting"
}

class ProjectException(val code: String) : IllegalArgumentException(code)

data class ProjectDraft(
    val name: String,
    val providerId: String,
    val rootIdentityKey: String,
    val rootDisplayName: String,
    val source: String,
)

data class ProjectSubjectBinding(
    val projectId: String,
    val subjectType: String,
    val subjectId: String,
)
