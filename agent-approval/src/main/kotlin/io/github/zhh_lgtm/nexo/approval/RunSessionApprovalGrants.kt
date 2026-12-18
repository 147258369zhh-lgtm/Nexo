package io.github.zhh_lgtm.nexo.approval

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory per-run `FOR_THIS_RUN` and one-shot resume grants.
 * Never persists across app restarts and NEVER applies to any of the 4 Hard Red Lines.
 */
object RunSessionApprovalGrants {
    private data class OnceGrant(
        val approvalId: String,
        val toolName: String,
        val argumentsDigest: String?,
    )

    private val runGrants = ConcurrentHashMap<String, MutableSet<String>>()
    private val onceGrants = ConcurrentHashMap<String, MutableList<OnceGrant>>()

    fun grantForRun(runId: String, toolName: String, scopeKey: String? = null) {
        if (runId.isBlank() || toolName.isBlank()) return
        val set = runGrants.computeIfAbsent(runId) { ConcurrentHashMap.newKeySet() }
        set.add("tool:$toolName")
        if (!scopeKey.isNullOrBlank()) set.add("scope:$scopeKey")
    }

    fun isGrantedForRun(runId: String, toolName: String, scopeKey: String? = null): Boolean {
        if (runId.isBlank()) return false
        val set = runGrants[runId] ?: return false
        return "tool:$toolName" in set || (!scopeKey.isNullOrBlank() && "scope:$scopeKey" in set)
    }

    fun grantOnce(runId: String, approvalId: String, toolName: String, argumentsDigest: String?) {
        if (runId.isBlank() || toolName.isBlank()) return
        val list = onceGrants.computeIfAbsent(runId) { Collections.synchronizedList(mutableListOf()) }
        list.add(OnceGrant(approvalId, toolName, argumentsDigest))
    }

    fun consumeOnce(runId: String, toolName: String, argumentsDigest: String?): Boolean {
        if (runId.isBlank()) return false
        val list = onceGrants[runId] ?: return false
        synchronized(list) {
            val iterator = list.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val digestMatches = entry.argumentsDigest.isNullOrBlank() ||
                    argumentsDigest.isNullOrBlank() ||
                    entry.argumentsDigest == argumentsDigest
                if (entry.toolName == toolName && digestMatches) {
                    iterator.remove()
                    return true
                }
            }
        }
        return false
    }

    fun clearRun(runId: String) {
        if (runId.isBlank()) return
        runGrants.remove(runId)
        onceGrants.remove(runId)
    }

    fun clearAllForTests() {
        runGrants.clear()
        onceGrants.clear()
    }
}
