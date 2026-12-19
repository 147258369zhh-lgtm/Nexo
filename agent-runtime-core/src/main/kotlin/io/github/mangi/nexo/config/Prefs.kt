package io.github.mangi.nexo.config

import android.content.Context
import android.content.SharedPreferences
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId

/**
 * 模块配置中枢。
 *
 * - Hook 进程（system_server / SystemUI / Google / 系统助手等）在模块加载时调用
 *   [attachRemote]，缓存框架提供的只读 [SharedPreferences]；之后所有拦截回调用 [isEnabled]
 *   读取当前进程持有的 remote preferences。
 * - Nexo Runtime 自己消费的开关保存在 App 私有配置中，不依赖 Xposed Service。
 * - 远端设置的写入和连接管理归系统集成层，两个进程使用同一配置组。
 */
object Prefs {

    /** 远程配置组名，UI 写入与 Hook 读取必须一致。 */
    const val GROUP = "nexo_prefs"

    private const val LOCAL_AGENT_GROUP = "nexo_agent_preferences"

    val Keys = NexoPreferenceKeys

    /** Hook 进程缓存的只读 remote preferences，由 ModuleMain 在 onModuleLoaded 注入。 */
    @Volatile
    private var remote: SharedPreferences? = null

    @Volatile
    private var localAgent: SharedPreferences? = null

    /** App 进程调用：初始化不依赖 Xposed Service 的 Agent 配置。 */
    fun initLocal(context: Context) {
        if (localAgent == null) {
            synchronized(this) {
                if (localAgent == null) {
                    localAgent = context.applicationContext.getSharedPreferences(
                        LOCAL_AGENT_GROUP,
                        Context.MODE_PRIVATE,
                    )
                }
            }
        }
    }

    /** Hook 进程调用：缓存框架提供的只读 SharedPreferences。 */
    fun attachRemote(prefs: SharedPreferences?) {
        remote = prefs
    }

    /** Hook 进程监听框架下发的配置变化；listener 必须由调用方在进程生命周期内强引用。 */
    fun registerRemoteListener(listener: SharedPreferences.OnSharedPreferenceChangeListener): Boolean {
        val preferences = remote ?: return false
        preferences.registerOnSharedPreferenceChangeListener(listener)
        return true
    }

    fun unregisterRemoteListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        runCatching { remote?.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    /** <1ms 内存直读官方 Hook 模块热开关，零磁盘 I/O，无需重启设备。 */
    fun isHookModuleEnabled(moduleId: HookModuleId): Boolean = isHookModuleEnabled(remote, moduleId)

    fun isHookModuleEnabled(preferences: SharedPreferences?, moduleId: HookModuleId): Boolean =
        runCatching {
            preferences?.getBoolean(moduleId.enabledPrefKey, moduleId.defaultEnabled)
        }.getOrNull() ?: moduleId.defaultEnabled

    /** 读取官方 Hook 模块熔断重置代数，供 2-strike 自动熔断器无重启恢复。 */
    fun hookResetGeneration(moduleId: HookModuleId): Long = hookResetGeneration(remote, moduleId)

    fun hookResetGeneration(preferences: SharedPreferences?, moduleId: HookModuleId): Long =
        runCatching {
            preferences?.getLong(moduleId.resetGenerationPrefKey, 0L)
        }.getOrNull() ?: 0L

    /** UI 进程同步写入官方 Hook 模块热开关（同步 commit 到 LSPosed RemotePreferences）。 */
    fun setHookModuleEnabled(preferences: SharedPreferences?, moduleId: HookModuleId, enabled: Boolean): Boolean {
        val prefs = preferences ?: return false
        return runCatching {
            prefs.edit().putBoolean(moduleId.enabledPrefKey, enabled).commit()
        }.getOrDefault(false)
    }

    /** UI 进程递增熔断重置代数，唤醒被 2-strike 自动熔断停用的官方模块。 */
    fun incrementHookResetGeneration(preferences: SharedPreferences?, moduleId: HookModuleId): Long? {
        val prefs = preferences ?: return null
        val next = hookResetGeneration(prefs, moduleId) + 1L
        val committed = runCatching {
            prefs.edit().putLong(moduleId.resetGenerationPrefKey, next).commit()
        }.getOrDefault(false)
        return next.takeIf { committed }
    }

    /** 读取辅助/手势 Hook 子系统熔断重置代数（零磁盘 I/O，无重启恢复）。 */
    fun auxiliaryHookResetGeneration(wireId: String): Long = auxiliaryHookResetGeneration(remote, wireId)

    fun auxiliaryHookResetGeneration(preferences: SharedPreferences?, wireId: String): Long =
        runCatching {
            preferences?.getLong(auxiliaryHookResetKey(wireId), 0L)
        }.getOrNull() ?: 0L

    /** UI 进程递增辅助/手势 Hook 子系统熔断重置代数，唤醒已熔断的隔离守卫。 */
    fun incrementAuxiliaryHookResetGeneration(preferences: SharedPreferences?, wireId: String): Long? {
        val prefs = preferences ?: return null
        val next = auxiliaryHookResetGeneration(prefs, wireId) + 1L
        val committed = runCatching {
            prefs.edit().putLong(auxiliaryHookResetKey(wireId), next).commit()
        }.getOrDefault(false)
        return next.takeIf { committed }
    }

    private fun auxiliaryHookResetKey(wireId: String): String = "hook_aux_${wireId}_reset_gen"

    /**
     * 读取布尔开关。remote 不可用（框架未注入或调用失败）时回退各功能自己的默认值；
     * 默认值与设置页展示保持一致。
     */
    fun isEnabled(key: String): Boolean {
        if (key == Keys.AGENT_MAIN_RESOURCE_LIMIT ||
            key == Keys.AGENT_CHILD_RESOURCE_LIMIT ||
            key == Keys.AGENT_BACKGROUND_RESOURCE_LIMIT
        ) {
            return false
        }
        val default = Keys.BOOLEAN_DEFAULTS[key] ?: true
        val preferences = if (key in Keys.LOCAL_AGENT_KEYS) localAgent ?: remote else remote
        return preferences?.getBoolean(key, default) ?: default
    }

    fun getString(key: String): String {
        return remote?.getString(key, "") ?: ""
    }

    fun powerAssistantTarget(): PowerAssistantTarget = powerAssistantTarget(remote)

    fun powerAssistantTarget(preferences: SharedPreferences?): PowerAssistantTarget {
        val persistedValue = runCatching {
            preferences?.getString(Keys.POWER_KEY_ASSISTANT_TARGET, null)
        }.getOrNull()
        val legacyDefault = Keys.BOOLEAN_DEFAULTS.getValue(Keys.POWER_KEY_TAKEOVER)
        val legacyTakeover = runCatching {
            preferences?.getBoolean(Keys.POWER_KEY_TAKEOVER, legacyDefault)
        }.getOrNull() ?: legacyDefault
        return PowerAssistantTarget.resolve(persistedValue, legacyTakeover)
    }

    /** Nexo 设置页与 Runtime 使用的本地 Agent 配置，不依赖 LSPosed。 */
    fun localAgentPreferences(): SharedPreferences? = localAgent

    /**
     * 首次升级优先把已有 RemotePreferences 值迁入本地；之后本地值是事实源，并在框架
     * 可用时回写远端，让仍在目标进程中组装请求的 Hook 入口拿到一致的初始配置。
     */
    fun reconcileAgentPreferences(remotePreferences: SharedPreferences?) {
        val local = localAgent ?: return
        remotePreferences ?: return
        val localEditor = local.edit()
        val remoteEditor = remotePreferences.edit()
        var updateLocal = false
        var updateRemote = false

        Keys.LOCAL_AGENT_KEYS.forEach { key ->
            val default = Keys.BOOLEAN_DEFAULTS.getValue(key)
            when {
                local.contains(key) -> {
                    val value = local.getBoolean(key, default)
                    if (!remotePreferences.contains(key) || remotePreferences.getBoolean(key, default) != value) {
                        remoteEditor.putBoolean(key, value)
                        updateRemote = true
                    }
                }
                remotePreferences.contains(key) -> {
                    val value = remotePreferences.getBoolean(key, default)
                    if (!local.contains(key) || local.getBoolean(key, default) != value) {
                        localEditor.putBoolean(key, value)
                        updateLocal = true
                    }
                }
            }
        }
        if (updateLocal) localEditor.commit()
        if (updateRemote) runCatching { remoteEditor.commit() }
    }
}
