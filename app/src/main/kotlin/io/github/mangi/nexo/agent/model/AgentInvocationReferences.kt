package io.github.mangi.nexo.agent.model

/** Stable invocation references survive draft persistence and message forwarding. They never grant permission. */
internal object AgentInvocationReferences {
    data class Reference(
        val kind: String,
        val id: String?,
        val label: String,
        val start: Int,
        val end: Int,
        val display: String,
    ) {
        val isSkill: Boolean get() = kind == "Skill"
    }

    fun token(kind: String, id: String, label: String): String =
        AgentModelInvocationReferences.token(kind, id, label)

    fun parse(text: CharSequence): List<Reference> = AgentModelInvocationReferences.parse(text).map { reference ->
        Reference(
            kind = reference.kind,
            id = reference.id,
            label = reference.label,
            start = reference.start,
            end = reference.end,
            display = reference.display,
        )
    }
}
