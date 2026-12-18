package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.BuildConfig

internal val LocalModelNativeCrashGuard = NativeModelCrashGuard(
    applicationVersion = "${BuildConfig.VERSION_NAME}/${BuildConfig.VERSION_CODE}",
)
