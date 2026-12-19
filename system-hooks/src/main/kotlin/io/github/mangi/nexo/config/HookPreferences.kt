package io.github.mangi.nexo.config

import android.content.SharedPreferences
import io.github.libxposed.service.XposedService

/** Owns the writable service connection. Hook readers use the snapshot held by Prefs. */
object HookPreferences {
    @Volatile
    private var cachedRemoteService: XposedService? = null
    @Volatile
    private var cachedRemotePreferences: SharedPreferences? = null

    /**
     * UI 进程获取可写的 RemotePreferences。
     *
     * [XposedService.getRemotePreferences] 的 commit 会同步等待 binder 提交到 LSPosed
     * 数据库，失败返回 false；service 未就绪时返回 null，让 UI 保持不可写。
     */
    fun remotePreferencesForUi(service: XposedService?): SharedPreferences? {
        if (service == null) return null
        if (cachedRemoteService === service) return cachedRemotePreferences
        return runCatching { service.getRemotePreferences(Prefs.GROUP) }.getOrNull()?.also { preferences ->
            cachedRemoteService = service
            cachedRemotePreferences = preferences
        }
    }

    fun cachedRemotePreferencesForUi(service: XposedService?): SharedPreferences? =
        cachedRemotePreferences.takeIf { service != null && cachedRemoteService === service }

    fun clearRemotePreferencesCache(service: XposedService) {
        if (cachedRemoteService === service) {
            cachedRemoteService = null
            cachedRemotePreferences = null
        }
    }

    fun reconcileAgentPreferences(service: XposedService?) {
        val remotePreferences = remotePreferencesForUi(service) ?: return
        Prefs.reconcileAgentPreferences(remotePreferences)
    }

    /**
     * 同步写入布尔值。RemotePreferences 的 [commit] 先更新本进程 map 再同步等待 binder 提交，
     * 失败（binder RemoteException）返回 false 但本进程 map 已被改写——此时 hook 进程收不到新值。
     * 返回是否提交成功，供调用方决定是否更新 UI。
     */
    fun putBooleanSync(prefs: SharedPreferences, key: String, value: Boolean): Boolean =
        runCatching { prefs.edit().putBoolean(key, value).commit() }.getOrDefault(false)

    fun putStringSync(prefs: SharedPreferences, key: String, value: String): Boolean =
        runCatching {
            prefs.edit().putString(key, value).apply {
                if (key == Prefs.Keys.POWER_KEY_ASSISTANT_TARGET) {
                    // Re-selecting the same target is still an explicit request. Persist
                    // its id with the target so a delayed callback cannot apply an old choice.
                    putString(
                        Prefs.Keys.ASSISTANT_SELECTION_REQUEST,
                        "${android.os.Process.myUserHandle().hashCode()}:${java.util.UUID.randomUUID()}",
                    )
                }
            }.commit()
        }.getOrDefault(false)
}
