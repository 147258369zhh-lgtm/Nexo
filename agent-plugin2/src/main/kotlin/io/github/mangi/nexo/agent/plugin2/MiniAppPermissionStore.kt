package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class MiniAppPermissionState(
    val capability: String,
    val label: String,
    val description: String,
    val declared: Boolean,
    val granted: Boolean,
    val requiresExplicitConsent: Boolean,
)

/**
 * Granular per-app permission store backed by SharedPreferences.
 * - Default safe capabilities (`storage`, `files.private`, `notify`) are auto-allowed when declared,
 *   yet can still be revoked at any time with immediate enforcement.
 * - Elevated capabilities (`models.generate`, `tools.invoke`, `files.export`, `files.import`) stay
 *   denied until explicitly granted by the user.
 * - Host privileges (`root`, `shell`, `adb`, `accessibility`, `device_control`) can NEVER be granted.
 */
class MiniAppPermissionStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("nexo_miniapp_permissions", Context.MODE_PRIVATE)
    private val _revision = MutableStateFlow(0L)
    private val grantVersions = mutableMapOf<String, Long>()
    val revisionFlow: StateFlow<Long> = _revision.asStateFlow()

    fun isDeclared(record: Plugin2Record, capability: String): Boolean {
        if (capability == MiniAppPermissions.NETWORK_FETCH && record.manifest.network.allowedDomains.isNotEmpty()) {
            return true
        }
        if (capability in record.manifest.permissions) return true
        val mini = record.manifest.miniApp
        if (mini != null) return capability in mini.permissions
        return capability in MiniAppPermissions.DEFAULT_GRANTED
    }

    fun isToggleEnabledOrDefault(pluginId: String, capability: String, defaultGranted: Boolean): Boolean {
        val key = prefKey(pluginId, capability)
        return if (prefs.contains(key)) prefs.getBoolean(key, false) else defaultGranted
    }

    fun isGranted(record: Plugin2Record, capability: String): Boolean {
        if (capability in MiniAppPermissions.FORBIDDEN_HOST_PRIVILEGES) return false
        if (capability !in MiniAppPermissions.ALL) return false
        if (!isDeclared(record, capability)) return false
        val key = prefKey(record.id, capability)
        return if (prefs.contains(key)) {
            prefs.getBoolean(key, false)
        } else {
            capability in MiniAppPermissions.DEFAULT_GRANTED
        }
    }

    @Synchronized
    fun grantVersion(pluginId: String, capability: String): Long =
        grantVersions[prefKey(pluginId, capability)] ?: 0L

    @Synchronized
    fun grantedVersion(record: Plugin2Record, capability: String): Long? =
        if (isGranted(record, capability)) grantVersion(record.id, capability) else null

    @Synchronized
    fun grantVersions(pluginId: String, capabilities: Collection<String>): Map<String, Long> =
        capabilities.associateWith { grantVersion(pluginId, it) }

    @Synchronized
    fun approveMediaRequest(record: Plugin2Record, expected: Map<String, Long>): Map<String, Long>? {
        val media = Plugin2PageMediaCapability.entries.map { it.capability }
        if (expected.isEmpty() || expected.any { (cap, version) ->
                cap !in media || !isDeclared(record, cap) || grantVersion(record.id, cap) != version
            }) return null
        expected.keys.forEach { setGrant(record.id, it, true) }
        return grantVersions(record.id, expected.keys)
    }

    @Synchronized
    fun useCurrentGrants(record: Plugin2Record, expected: Map<String, Long>, use: () -> Unit): Boolean {
        if (expected.isEmpty() || expected.any { (cap, version) -> grantedVersion(record, cap) != version }) return false
        use()
        return true
    }

    @Synchronized
    fun setGrant(pluginId: String, capability: String, granted: Boolean) {
        if (capability in MiniAppPermissions.FORBIDDEN_HOST_PRIVILEGES) return
        require(capability in MiniAppPermissions.ALL) { "未知权限：$capability" }
        val key = prefKey(pluginId, capability)
        val previous = prefs.getBoolean(key, capability in MiniAppPermissions.DEFAULT_GRANTED)
        prefs.edit().putBoolean(key, granted).apply()
        if (previous != granted) grantVersions[key] = (grantVersions[key] ?: 0L) + 1L
        _revision.update { it + 1 }
    }

    fun listStates(record: Plugin2Record): List<MiniAppPermissionState> {
        val declaredPerms = buildList {
            addAll(
                record.manifest.miniApp?.permissions
                    ?: listOf(MiniAppPermissions.STORAGE, MiniAppPermissions.FILES_PRIVATE, MiniAppPermissions.NOTIFY),
            )
            addAll(record.manifest.permissions)
            if (record.manifest.network.allowedDomains.isNotEmpty()) {
                add(MiniAppPermissions.NETWORK_FETCH)
            }
        }
        return declaredPerms.distinct().mapNotNull { cap ->
            if (cap !in MiniAppPermissions.ALL) return@mapNotNull null
            MiniAppPermissionState(
                capability = cap,
                label = MiniAppPermissions.labelFor(cap),
                description = descriptionFor(cap),
                declared = true,
                granted = isGranted(record, cap),
                requiresExplicitConsent = cap in MiniAppPermissions.EXPLICIT_CONSENT_REQUIRED,
            )
        }
    }

    @Synchronized
    fun clearForApp(pluginId: String) {
        val prefix = "grant:$pluginId:"
        val editor = prefs.edit()
        var removed = false
        prefs.all.keys.forEach { k ->
            if (k.startsWith(prefix)) {
                editor.remove(k)
                grantVersions[k] = (grantVersions[k] ?: 0L) + 1L
                removed = true
            }
        }
        if (removed) {
            editor.apply()
            _revision.update { it + 1 }
        }
    }

    private fun prefKey(pluginId: String, capability: String) = "grant:$pluginId:$capability"

    private fun descriptionFor(capability: String): String = when (capability) {
        MiniAppPermissions.STORAGE -> "在应用独立隔离的 SQLite 与键值存储中保存业务数据"
        MiniAppPermissions.FILES_PRIVATE -> "读写仅当前应用可见的私有数据目录文件"
        MiniAppPermissions.FILES_EXPORT -> "通过系统文件选择器主动导出文档或数据"
        MiniAppPermissions.FILES_IMPORT -> "通过系统文件选择器由用户选取文件导入应用"
        MiniAppPermissions.MODELS_GENERATE -> "请求宿主当前已配置的文本大模型生成分析或内容"
        MiniAppPermissions.MODELS_EMBED -> "通过宿主向量模型计算文本向量，不暴露密钥"
        MiniAppPermissions.TOOLS_INVOKE -> "调用经过授权的安全扩展工具，不包含系统 Root 或底层控制"
        MiniAppPermissions.NOTIFY -> "向用户展示应用内操作状态提示或发送本地通知"
        MiniAppPermissions.MICROPHONE -> "允许插件页面通过 WebView 采集麦克风实时音频输入"
        MiniAppPermissions.CAMERA -> "允许插件页面通过 WebView 使用摄像头图像采集"
        MiniAppPermissions.NETWORK_FETCH -> "允许插件按声明式域名白名单发起受控网络请求"
        MiniAppPermissions.WORKSPACE_TOOLS -> "允许插件受控读写共享 /workspace 文件并查询跨运行时对象句柄"
        MiniAppPermissions.SPEECH_ASR -> "使用宿主语音识别引擎转写沙箱或工作区音频"
        MiniAppPermissions.SPEECH_TTS -> "使用宿主语音合成引擎将文本生成音频文件"
        MiniAppPermissions.BUS_CALL -> "按授权与策略引擎规则调用已注册的能力总线工具"
        MiniAppPermissions.LOCATION -> "允许插件在前台获取当前设备定位坐标（仅限前台使用，不申请后台定位）"
        MiniAppPermissions.MEDIA_READ -> "允许插件在用户选择或确认后读取图片或最新系统截图"
        MiniAppPermissions.SCREEN_CAPTURE -> "允许插件在用户确认后截取当前应用或插件窗口画面"
        MiniAppPermissions.CLIPBOARD -> "允许插件读写系统剪贴板文本（读取后对外发请求触发红线确认）"
        else -> ""
    }
}
