package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import java.util.concurrent.ConcurrentHashMap

/**
 * 线程安全的动态 CLI 桥接注册中心。
 * 宿主内置命名空间（capabilities/memory/browser/artifact/notify）与 Stage 5B 插件/技能/MCP 命名空间
 * 均通过此注册表挂载到同一个 `nexo` CLI 入口，零文件冲突。
 */
class NexoCliBridgeRegistryImpl : CliBridgeRegistry {
    private val handlers = ConcurrentHashMap<String, CliBridgeHandler>()

    override fun register(handler: CliBridgeHandler) {
        val ns = handler.namespace.trim().lowercase()
        require(ns.matches(CliBridgeCommand.NAMESPACE_PATTERN)) {
            "Invalid CLI bridge namespace: ${handler.namespace}"
        }
        handlers[ns] = handler
    }

    override fun unregister(namespace: String): Boolean {
        val ns = namespace.trim().lowercase()
        return handlers.remove(ns) != null
    }

    override fun listCommands(): List<CliBridgeCommand> =
        handlers.values
            .flatMap { it.commands() }
            .sortedWith(compareBy(CliBridgeCommand::namespace, CliBridgeCommand::action))

    override fun resolve(namespace: String): CliBridgeHandler? {
        val ns = namespace.trim().lowercase()
        if (ns.isEmpty()) return null
        return handlers[ns]
    }

    fun namespaces(): Set<String> = handlers.keys.toSortedSet()

    fun clear() {
        handlers.clear()
    }

    companion object {
        val shared: NexoCliBridgeRegistryImpl by lazy { NexoCliBridgeRegistryImpl() }
    }
}
