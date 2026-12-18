package io.github.mangi.nexo.agent.model

fun ProviderRequest.localOutputTokenCeiling(): Int? =
    listOfNotNull(budgetOutputTokenCeiling, contextOutputTokenCeiling).onEach { require(it > 0) }.minOrNull()
