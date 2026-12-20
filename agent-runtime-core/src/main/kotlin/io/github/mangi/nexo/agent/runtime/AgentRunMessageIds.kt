package io.github.mangi.nexo.agent.runtime

/** Stable identifiers shared by live events, replay and recovery of saved messages. */
fun assistantMessageId(runId: String, round: Int, index: Int): String =
    "${assistantMessagePrefix(runId)}$round-$index"

fun thinkingMessageId(runId: String, round: Int, index: Int): String =
    "$runId-thinking-$round-$index"

fun thinkingFallbackMessageId(runId: String, round: Int): String =
    "$runId-thinking-$round-fallback"

fun isAssistantMessageForRound(messageId: String, runId: String, round: Int): Boolean {
    val legacyId = "${assistantMessagePrefix(runId)}$round"
    return messageId == legacyId || messageId.startsWith("$legacyId-")
}

fun isThinkingMessageForRound(messageId: String, runId: String, round: Int): Boolean {
    val prefix = "$runId-thinking-$round"
    return messageId == prefix || messageId.startsWith("$prefix-")
}

fun toolActivityMessageId(runId: String, round: Int, toolCallId: String): String =
    "$runId-tool-$round-${toolCallId.ifBlank { "unknown" }}"

fun String.assistantRound(runId: String): Int? =
    removePrefix(assistantMessagePrefix(runId))
        .takeIf { it != this }
        ?.substringBefore('-')
        ?.toIntOrNull()

private fun assistantMessagePrefix(runId: String): String =
    "assistant-$runId-"

fun isAssistantMessageForRun(messageId: String, runId: String): Boolean =
    messageId == "assistant-$runId" ||
        messageId.startsWith(assistantMessagePrefix(runId))

fun supplementMessageId(runId: String, index: Int): String = "user-$runId-supplement-$index"

// The first attachment retains the historical ID used by persisted conversations.
fun artifactMessageId(baseId: String, index: Int, artifactId: String): String =
    if (index == 0) baseId else "$baseId:$artifactId"
