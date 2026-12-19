package io.github.mangi.nexo.hook.system

import io.github.mangi.nexo.hook.hyperos.HyperOsPowerHooks
import io.github.mangi.nexo.core.HookInstallation
import io.github.mangi.nexo.core.ModuleLogger

import io.github.libxposed.api.XposedModule

internal object SystemServerHooks {

    fun install(
        module: XposedModule,
        logger: ModuleLogger,
        classLoader: ClassLoader
    ): HookInstallation = HookInstallation.combine(
        group = "SystemServer",
        installations = listOf(
            AccessibilityProtectionHooks.install(module, logger, classLoader),
            AssistantManager.install(module, logger, classLoader),
            HotwordSelfHealHooks.install(module, logger, classLoader),
            PowerHooks.install(module, logger, classLoader),
            HyperOsPowerHooks.install(module, logger, classLoader),
            VirtualDisplaySystemHooks.install(module, logger, classLoader),
            FlagSecureHooks.install(module, logger, classLoader),
        )
    )
}
