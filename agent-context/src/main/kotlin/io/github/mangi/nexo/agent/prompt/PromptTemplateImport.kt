package io.github.mangi.nexo.agent.prompt

import java.util.UUID

/** Appending external templates never carries their source IDs or scope bindings. */
fun prepareImportedTemplates(
    current: List<PromptTemplate>,
    preview: PromptImportPreview,
    fallbackName: String,
): List<PromptTemplate>? {
    if (preview.templates.isEmpty()) return null
    if (current.size + preview.templates.size > PromptTemplateStore.MAX_TEMPLATES) return null
    val usedNames = current.mapTo(hashSetOf(), PromptTemplate::name)
    val now = System.currentTimeMillis()
    return preview.templates.map { template ->
        val name = uniquePromptImportedName(template.name, usedNames, fallbackName)
        usedNames += name
        template.copy(
            id = UUID.randomUUID().toString(),
            name = name,
            createdAt = now,
            updatedAt = now,
            source = template.source.ifBlank { "import" },
        )
    }
}

private fun uniquePromptImportedName(
    name: String,
    used: Set<String>,
    fallbackName: String,
): String {
    val base = name.trim()
        .ifBlank { fallbackName }
        .take(PromptTemplateStore.MAX_TEMPLATE_NAME_CHARS)
    if (base !in used) return base
    var index = 2
    while (true) {
        val suffix = " ($index)"
        val stem = base.take((PromptTemplateStore.MAX_TEMPLATE_NAME_CHARS - suffix.length).coerceAtLeast(1))
        val candidate = stem + suffix
        if (candidate !in used) return candidate
        index += 1
    }
}
