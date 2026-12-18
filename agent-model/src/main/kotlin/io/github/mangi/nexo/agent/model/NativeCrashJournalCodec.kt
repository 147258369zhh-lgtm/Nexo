package io.github.mangi.nexo.agent.model

import org.json.JSONObject

internal fun NativeModelFailure.toJson(): JSONObject = JSONObject()
    .put("recordId", recordId)
    .put("modelSha256", modelSha256)
    .put("engine", engine.name)
    .put("backend", backend)
    .put("runtimeId", runtimeId)
    .put("consecutiveCount", consecutiveCount)
    .put("lastPhase", lastPhase)
    .put("lastCrashAt", lastCrashAt)
    .put("lastDescription", lastDescription)
    .put("recordedAt", recordedAt)

internal fun decodeAttempt(json: JSONObject): NativeAttempt? = runCatching {
    NativeAttempt(
        recordId = json.getString("recordId"),
        modelSha256 = json.getString("modelSha256"),
        engine = NativeModelEngine.valueOf(json.getString("engine")),
        backend = json.getString("backend"),
        phase = json.optString("phase"),
        startedAt = json.getLong("startedAt"),
        runtimeId = json.getString("runtimeId"),
        processId = json.optInt("processId", 0),
        processName = json.optString("processName").takeIf { it.isNotBlank() },
        attemptId = json.optString("attemptId").takeIf { it.isNotBlank() },
    )
}.getOrNull()

internal fun decodeFailure(json: JSONObject): NativeModelFailure? = runCatching {
    val lastCrashAt = json.optLong("lastCrashAt")
    NativeModelFailure(
        recordId = json.getString("recordId"),
        modelSha256 = json.getString("modelSha256"),
        engine = NativeModelEngine.valueOf(json.getString("engine")),
        backend = json.getString("backend"),
        runtimeId = json.getString("runtimeId"),
        consecutiveCount = json.optInt("consecutiveCount"),
        lastPhase = json.optString("lastPhase"),
        lastCrashAt = lastCrashAt,
        lastDescription = json.optString("lastDescription"),
        recordedAt = if (json.has("recordedAt")) json.optLong("recordedAt") else lastCrashAt,
    )
}.getOrNull()
