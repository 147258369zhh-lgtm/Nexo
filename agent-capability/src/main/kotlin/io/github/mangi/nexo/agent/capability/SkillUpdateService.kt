package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.agent.skill.SkillIndexEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class SkillUpdateService(
    private val store: SkillUpdateStore,
    private val loadInstalled: () -> List<SkillIndexEntry>,
    private val search: suspend () -> SkillMarketSnapshot,
    private val onUpdates: (List<SkillMarketItem>) -> Unit,
) {
    fun lastState(): SkillUpdateState = store.read()

    suspend fun check(notify: Boolean = false): SkillUpdateState = withContext(Dispatchers.IO) {
        val state = try {
            val installed = loadInstalled().filter(SkillIndexEntry::installed).associateBy(SkillIndexEntry::id)
            val market = search()
            val updates = market.items
                .filter { item -> installed[item.skillId]?.let { SkillUpdatePolicy.hasAvailableUpdate(item, it) } == true }
                .distinctBy { it.skillId }
            SkillUpdateState(
                checkedAt = System.currentTimeMillis(),
                updates = updates,
                failedSourceCount = market.statuses.count { !it.succeeded },
            )
        } catch (failure: Throwable) {
            failure.rethrowMarketCancellation()
            store.read().copy(
                checkedAt = System.currentTimeMillis(),
                error = failure.message?.lineSequence()?.firstOrNull()?.trim()?.take(500)
                    ?: "Skill 更新检查失败",
            )
        }
        currentCoroutineContext().ensureActive()
        store.write(state)
        if (notify && state.error == null && state.updates.isNotEmpty()) onUpdates(state.updates)
        state
    }
}
