package io.github.mangi.nexo.agent.tool

import android.content.Context
import android.util.AtomicFile
import io.github.mangi.nexo.agent.device.RootShellDeviceController
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.util.concurrent.CancellationException
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Persists hashes of stable node attributes, never their original text. Each replayed tap is delegated to the caller. */
class PhoneMacroEngine(context: Context, scope: String) {
    private val directory = File(context.filesDir, "phone_macros/${digest(scope)}")
    private val validScope = scope.isNotBlank() && scope.length <= MAX_SCOPE_LENGTH
    private var recordingName: String? = null
    private val recordedSteps = mutableListOf<Signature>()
    private var recordingFailed = false

    @Synchronized
    fun isRecording(): Boolean = recordingName != null

    @Synchronized
    fun invalidateRecording() {
        if (recordingName != null) recordingFailed = true
    }

    @Synchronized
    fun start(name: String): JSONObject {
        if (!validScope || !validName(name)) return error("INVALID_NAME_OR_SCOPE")
        if (recordingName != null) return error("ALREADY_RECORDING")
        recordingName = name
        recordedSteps.clear()
        recordingFailed = false
        return JSONObject().put("ok", true).put("name", name)
    }

    @Synchronized
    fun record(args: JSONObject, frame: RootShellDeviceController.ElementObservation, success: Boolean) {
        if (recordingName == null) return
        val action = args.optString("action", args.optString("tool"))
        if (action != "tap_element" || !success || recordedSteps.size >= MAX_STEPS ||
            args.optString("observation_id") != frame.id || !args.has("index")) {
            recordingFailed = true
            return
        }
        val node = frame.nodes.singleOrNull { it.index == args.optInt("index", -1) }
        val signature = node?.let { signature(frame, it) }
        if (signature == null || frame.truncated ||
            frame.nodes.count { signature(frame, it) == signature } != 1) {
            recordingFailed = true
        } else recordedSteps.add(signature)
    }

    @Synchronized
    fun stop(expectedName: String? = null): JSONObject {
        val name = recordingName ?: return error("NOT_RECORDING")
        if (expectedName != null && expectedName != name) return error("RECORDING_NAME_MISMATCH")
        recordingName = null
        if (recordingFailed || recordedSteps.isEmpty()) {
            recordedSteps.clear()
            return error("INCOMPLETE_RECORDING")
        }
        val data = JSONObject().put("version", 2).put("steps", JSONArray().apply {
            recordedSteps.forEach { put(it.toJson()) }
        }).toString().toByteArray(Charsets.UTF_8)
        val count = recordedSteps.size
        recordedSteps.clear()
        return try {
            synchronized(storeLock) {
                if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
                    throw IOException("Cannot create macro directory")
                }
                val file = AtomicFile(macroFile(name))
                val stream = file.startWrite()
                try {
                    stream.write(data)
                    file.finishWrite(stream)
                } catch (failure: Exception) {
                    file.failWrite(stream)
                    throw failure
                }
            }
            JSONObject().put("ok", true).put("name", name).put("step_count", count)
        } catch (failure: IOException) {
            error("STORE_FAILED")
        }
    }

    suspend fun replay(
        name: String,
        observe: suspend () -> RootShellDeviceController.ElementObservation?,
        tap: suspend (JSONObject) -> JSONObject,
    ): JSONObject {
        if (isRecording()) return replayFailure("RECORDING_IN_PROGRESS", 0, 0)
        if (!validScope || !validName(name)) return replayFailure("INVALID_NAME_OR_SCOPE", 0, 0)
        val steps = load(name) ?: return replayFailure("MACRO_UNAVAILABLE", 0, 0)
        var executed = 0
        for (step in steps) {
            val frame = try { observe() } catch (failure: Exception) {
                propagateControlSignal(failure)
                return replayFailure("OBSERVATION_FAILED", executed, steps.size)
            } ?: return replayFailure("OBSERVATION_FAILED", executed, steps.size)
            if (frame.truncated) return replayFailure("AMBIGUOUS_TARGET", executed, steps.size)
            val candidates = frame.nodes.mapNotNull { node ->
                val candidate = signature(frame, node) ?: return@mapNotNull null
                val score = step.score(candidate)
                if (score == 0) null else node.index to score
            }.sortedByDescending { it.second }
            if (candidates.isEmpty()) return replayFailure("TARGET_NOT_FOUND", executed, steps.size)
            if (candidates.size > 1 && candidates[0].second == candidates[1].second) {
                return replayFailure("AMBIGUOUS_TARGET", executed, steps.size)
            }
            val result = try {
                tap(JSONObject().put("observation_id", frame.id).put("index", candidates[0].first))
            } catch (failure: Exception) {
                propagateControlSignal(failure)
                return replayFailure("TAP_FAILED", executed, steps.size)
            }
            if (!result.optBoolean("ok", false)) return replayFailure("TAP_FAILED", executed, steps.size)
            executed++
            if (result.has("after_observation_error") || result.has("intervention") ||
                result.optBoolean("observation_loop")) {
                return replayFailure("VERIFY_MANUALLY", executed, steps.size)
            }
        }
        return JSONObject().put("ok", true).put("executed_steps", executed).put("total_steps", steps.size)
    }

    private fun load(name: String): List<Signature>? = synchronized(storeLock) {
        val file = macroFile(name)
        if (!file.isFile || file.length() > MAX_FILE_BYTES) return@synchronized null
        try {
            val json = JSONObject(AtomicFile(file).readFully().toString(Charsets.UTF_8))
            if (json.optInt("version") != 2) return@synchronized null
            val raw = json.optJSONArray("steps") ?: return@synchronized null
            if (raw.length() !in 1..MAX_STEPS) return@synchronized null
            val steps = (0 until raw.length()).map { Signature.fromJson(raw.optJSONObject(it)) }
            if (steps.any { it == null }) null else steps.filterNotNull()
        } catch (failure: IOException) {
            null
        } catch (failure: JSONException) {
            null
        }
    }

    private fun macroFile(name: String) = File(directory, "${digest(name)}.json")

    private data class Signature(val pkg: String, val id: String, val clazz: String, val semantics: String) {
        fun toJson() = JSONObject().put("package", pkg).put("id", id).put("class", clazz).put("semantics", semantics)
        fun score(other: Signature): Int {
            // Permit a widget class change only with stable package, view id, label and state.
            if (pkg != other.pkg || semantics != other.semantics) return 0
            val score = 50 + (if (id == other.id) 35 else 0) + (if (clazz == other.clazz) 15 else 0)
            return score.takeIf { it >= 85 } ?: 0
        }

        companion object {
            fun fromJson(json: JSONObject?): Signature? {
                if (json == null) return null
                val fields = listOf("package", "id", "class", "semantics").map { json.optString(it) }
                if (fields.any { !it.matches(Regex("[0-9a-f]{64}")) }) return null
                return Signature(fields[0], fields[1], fields[2], fields[3])
            }
        }
    }

    companion object {
        private const val MAX_STEPS = 50
        private const val MAX_SCOPE_LENGTH = 128
        private const val MAX_FILE_BYTES = 32768L
        private val storeLock = Any()

        private fun validName(name: String) = name.isNotBlank() && name.length <= 80
        private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private fun signature(
            frame: RootShellDeviceController.ElementObservation,
            node: RootShellDeviceController.UiNode,
        ): Signature? {
            if (frame.packageName.isBlank() || node.packageName != frame.packageName || node.viewId.isBlank() ||
                node.className.isBlank() || node.text.isBlank() && node.desc.isBlank() ||
                node.editable || node.password || !node.enabled || !node.clickable) return null
            return Signature(digest(frame.packageName), digest(node.viewId), digest(node.className),
                digest(JSONArray().put(node.text).put(node.desc).put(node.hint).put(node.selected).put(node.checked).toString()))
        }

        private fun propagateControlSignal(failure: Exception) {
            if (failure is CancellationException || failure is InterruptedException ||
                failure is RunStopSignal || failure is RunSuspendedForApprovalException) throw failure
        }

        private fun error(code: String) = JSONObject().put("ok", false).put("code", code)
        private fun replayFailure(code: String, executed: Int, total: Int) = error(code)
            .put("fallback_to_model", code == "TARGET_NOT_FOUND" || code == "AMBIGUOUS_TARGET").put("executed_steps", executed).put("total_steps", total)
    }
}
