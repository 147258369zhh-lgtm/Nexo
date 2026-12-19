package io.github.mangi.nexo.hook.system

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.mangi.nexo.core.HookInstallation
import io.github.mangi.nexo.core.HookModuleGuard
import io.github.mangi.nexo.core.HookRegistrar
import io.github.mangi.nexo.core.HookSupport
import io.github.mangi.nexo.core.ModuleLogger
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId

/**
 * Official built-in module [HookModuleId.ALLOW_SCREENSHOT_FLAG_SECURE].
 *
 * Statelessly bypasses `FLAG_SECURE` inside `system_server` (`WindowState#isSecureLocked()`
 * with `WindowManagerService#isSecureLocked(WindowState)` fallback) when hot-enabled.
 * Toggling OFF immediately restores original `isSecureLocked()` return values with zero reboot.
 */
internal object FlagSecureHooks {
    private const val WINDOW_STATE_CLASS = "com.android.server.wm.WindowState"
    private const val WINDOW_MANAGER_SERVICE_CLASS = "com.android.server.wm.WindowManagerService"

    fun install(
        module: XposedModule,
        rootLogger: ModuleLogger,
        classLoader: ClassLoader,
    ): HookInstallation {
        val hooks = HookRegistrar(module, rootLogger, "FlagSecure")
        var incompatible = false
        var incompatibleDetail = ""
        val installation = hooks.install {
            val windowStateClass = HookSupport.findClassOrNull(classLoader, WINDOW_STATE_CLASS)
            val wsIsSecure = windowStateClass?.let { clazz ->
                HookSupport.findDeclaredMethods(clazz, makeAccessible = true) { method ->
                    method.name == "isSecureLocked" &&
                        method.parameterCount == 0 &&
                        method.returnType == Boolean::class.javaPrimitiveType
                }.firstOrNull()
            }

            if (wsIsSecure != null) {
                hooks.interceptGuarded(
                    moduleId = HookModuleId.ALLOW_SCREENSHOT_FLAG_SECURE,
                    id = "system.flag-secure-window-state",
                    executable = wsIsSecure,
                    description = "WindowState.isSecureLocked()",
                ) {
                    false
                }
            }

            val wmsClass = HookSupport.findClassOrNull(classLoader, WINDOW_MANAGER_SERVICE_CLASS)
            val wmsIsSecure = if (wmsClass != null && windowStateClass != null) {
                HookSupport.findDeclaredMethods(wmsClass, makeAccessible = true) { method ->
                    method.name == "isSecureLocked" &&
                        method.parameterCount == 1 &&
                        method.parameterTypes[0].isAssignableFrom(windowStateClass) &&
                        method.returnType == Boolean::class.javaPrimitiveType
                }.firstOrNull()
            } else {
                null
            }

            if (wmsIsSecure != null) {
                hooks.interceptGuarded(
                    moduleId = HookModuleId.ALLOW_SCREENSHOT_FLAG_SECURE,
                    id = "system.flag-secure-wms",
                    executable = wmsIsSecure,
                    description = "WindowManagerService.isSecureLocked(WindowState)",
                ) {
                    false
                }
            }

            if (wsIsSecure == null && wmsIsSecure == null) {
                incompatible = true
                incompatibleDetail = "未找到 WindowState/WindowManagerService.isSecureLocked 目标方法"
                hooks.missing(
                    id = "system.flag-secure",
                    description = "FLAG_SECURE 截图放行入口",
                    detail = incompatibleDetail,
                )
            }
        }
        hooks.reportTelemetry(
            moduleId = HookModuleId.ALLOW_SCREENSHOT_FLAG_SECURE,
            installIncompatible = incompatible,
            incompatibleDetail = incompatibleDetail,
        )
        return installation
    }

    /** Testable stateless callback body; guarded by [HookModuleGuard]. */
    internal fun interceptIsSecureLocked(
        chain: XposedInterface.Chain,
        guard: HookModuleGuard = HookModuleGuard.shared,
        beforeAllow: () -> Unit = {},
    ): Any? = guard.execute(HookModuleId.ALLOW_SCREENSHOT_FLAG_SECURE, chain) {
        beforeAllow()
        false
    }
}
