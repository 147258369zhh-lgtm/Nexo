package io.github.mangi.nexo.fork.projects

internal fun ProjectSubjectBindingEntity.toModel() = ProjectSubjectBinding(
    projectId = projectId,
    subjectType = subjectType,
    subjectId = subjectId,
)
