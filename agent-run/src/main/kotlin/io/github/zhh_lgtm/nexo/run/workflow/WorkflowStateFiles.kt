package io.github.zhh_lgtm.nexo.run.workflow

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import org.json.JSONObject

/** One process-local owner for persisted state and subscriptions of all conversation scopes. */
class WorkflowStateFiles(filesDir: File) {
    private val directory = File(filesDir, "workflow-state")

    // Each active card has a conflated invalidation of its own. A burst in another
    // conversation cannot evict this scope's last commit while its collector is busy.
    private val observers = mutableMapOf<String, MutableSet<SendChannel<Unit>>>()

    fun <T> observe(scopeId: String, snapshot: (String) -> T) = callbackFlow<Unit> {
        synchronized(this@WorkflowStateFiles) {
            observers.getOrPut(scopeId) { mutableSetOf() }.add(channel)
            trySend(Unit) // include commits before subscription, including after a restart
        }
        awaitClose {
            synchronized(this@WorkflowStateFiles) {
                val listeners = observers[scopeId] ?: return@synchronized
                listeners.remove(channel)
                if (listeners.isEmpty()) observers.remove(scopeId)
            }
        }
    }.conflate()
        .map { snapshot(scopeId) }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    /** Admission cannot silently replace a corrupt goal budget with the default budget. */
    @Synchronized
    fun readForExecution(scopeId: String): JSONObject {
        val target = file(scopeId)
        if (!target.exists()) return JSONObject()
        val root = JSONObject(target.readText(Charsets.UTF_8))
        check(root.optInt("version") == 1 && root.optString("scope_id") == scopeId) { "WORKFLOW_STATE_INVALID" }
        check(!root.has("goal") || root.isNull("goal") || root.optJSONObject("goal") != null) { "GOAL_STATE_INVALID" }
        return root
    }

    /** Removes persisted workflow state file when a conversation is deleted. */
    @Synchronized
    fun deleteScope(scopeId: String) {
        if (scopeId.isBlank()) return
        val removed = runCatching { file(scopeId).delete() }.getOrDefault(false)
        if (removed) observers[scopeId]?.forEach { it.trySend(Unit) }
    }

    @Synchronized
    fun readForDisplay(scopeId: String): JSONObject {
        val file = file(scopeId)
        if (!file.exists()) return JSONObject()
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }
            .getOrDefault(JSONObject())
    }

    @Synchronized
    fun write(scopeId: String, state: JSONObject, beforeReplace: () -> Unit = {}) {
        val target = file(scopeId)
        target.parentFile?.mkdirs()
        val temporary = File(target.parentFile, "${target.name}.tmp-${UUID.randomUUID()}")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(state.toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            beforeReplace()
            runCatching {
                Files.move(
                    temporary.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            }.getOrElse {
                beforeReplace()
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            observers[scopeId]?.forEach { it.trySend(Unit) }
        } catch (failure: Throwable) {
            temporary.delete()
            throw failure
        }
    }

    private fun file(scopeId: String): File {
        require(scopeId.matches(Regex("[A-Za-z0-9._:-]{1,256}"))) { "Invalid workflow scope" }
        val digest = MessageDigest.getInstance("SHA-256").digest(scopeId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(directory, "$digest.json")
    }
}
