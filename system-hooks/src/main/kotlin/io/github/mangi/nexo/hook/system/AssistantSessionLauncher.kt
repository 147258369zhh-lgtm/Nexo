package io.github.mangi.nexo.hook.system

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import io.github.mangi.nexo.config.PowerAssistantTarget
import io.github.mangi.nexo.core.AssistantContextFlags
import io.github.mangi.nexo.core.ModuleConfig
import io.github.mangi.nexo.core.ModuleLogger
import io.github.mangi.nexo.core.safeLogType

internal object AssistantSessionLauncher {
    private const val SHOW_SOURCE_PUSH_TO_TALK = 1 shl 5
    private const val DEFAULT_SHOW_FLAGS = SHOW_SOURCE_PUSH_TO_TALK

    fun showAssistantSession(
        context: Context,
        target: PowerAssistantTarget,
        logger: ModuleLogger,
        source: String,
        logFailures: Boolean = false
    ): Boolean {
        val binding = assistantBindingFor(target) ?: return false
        val userId = resolveCurrentUserId()
        if (!hasAssistantSettings(context, userId, binding)) {
            logShowSessionFailure(
                logger,
                "${source}_${target.persistedValue}_not_active",
                logFailures,
            ) { "$source: ${binding.displayName} 尚未成为当前用户的默认助理" }
            return false
        }
        val service = resolveVoiceInteractionService(logger, source, logFailures) ?: return false

        // Secure settings can change before VoiceInteractionManager replaces its
        // active implementation. Never consume a Nexo trigger by showing the old assistant.
        val activeComponent = runCatching {
            service.javaClass.methods.firstOrNull {
                it.name == "getActiveServiceComponentName" && it.parameterTypes.isEmpty()
            }?.invoke(service) as? ComponentName
        }.getOrNull()
        if (activeComponent?.flattenToString() != binding.componentName) {
            logShowSessionFailure(logger, "${source}_assistant_switch_pending", logFailures) {
                "$source: 默认助理服务尚未完成切换，改用应用入口"
            }
            return false
        }

        if (isKeyguardLocked(context)) {
            val launchFromKeyguardMethod = service.javaClass.methods.firstOrNull {
                it.name == "launchVoiceAssistFromKeyguard" && it.parameterTypes.isEmpty()
            }
            val supportsLaunchMethod = service.javaClass.methods.firstOrNull {
                it.name == "activeServiceSupportsLaunchFromKeyguard" && it.parameterTypes.isEmpty()
            }
            val supportsLaunch = runCatching {
                supportsLaunchMethod?.invoke(service) as? Boolean ?: false
            }.getOrDefault(false)
            if (supportsLaunch && launchFromKeyguardMethod != null) {
                return runCatching {
                    launchFromKeyguardMethod.invoke(service)
                    logger.debug {
                        "$source: 已通过 voiceinteraction 从锁屏启动 ${binding.displayName}"
                    }
                    true
                }.getOrElse { throwable ->
                    logShowSessionFailure(
                        logger,
                        "${source}_launch_keyguard_failed",
                        logFailures
                    ) {
                        "$source: launchVoiceAssistFromKeyguard 失败，type=${throwable.safeLogType()}"
                    }
                    false
                }
            }
        }

        val showSessionMethod = service.javaClass.methods.firstOrNull {
            it.name == "showSessionForActiveService" && it.parameterTypes.size == 5
        }
        if (showSessionMethod == null) {
            logShowSessionFailure(
                logger,
                "${source}_voice_service_missing_show",
                logFailures
            ) { "$source: voiceinteraction 缺少 showSessionForActiveService" }
            return false
        }

        return runCatching {
            showSessionMethod.invoke(
                service,
                Bundle(),
                DEFAULT_SHOW_FLAGS or if (binding.target == PowerAssistantTarget.NEXO) {
                    AssistantContextFlags.forSdk(Build.VERSION.SDK_INT)
                } else 0,
                null,
                null,
                null
            ) as? Boolean ?: false
        }.onFailure { throwable ->
            logShowSessionFailure(
                logger,
                "${source}_voice_service_failed",
                logFailures
            ) {
                "$source: 调用 showSessionForActiveService 失败，type=${throwable.safeLogType()}"
            }
        }.getOrDefault(false).also { shown ->
            if (!shown) {
                logShowSessionFailure(
                    logger,
                    "${source}_voice_service_returned_false",
                    logFailures
                ) { "$source: showSessionForActiveService 返回 false" }
            }
        }
    }

    private fun resolveVoiceInteractionService(
        logger: ModuleLogger,
        source: String,
        logFailures: Boolean
    ): Any? {
        val binder = runCatching {
            val serviceManagerClass = Class.forName("android.os.ServiceManager")
            val getServiceMethod = serviceManagerClass.getDeclaredMethod("getService", String::class.java)
            getServiceMethod.invoke(null, ModuleConfig.VOICE_INTERACTION_SERVICE) as? IBinder
        }.getOrNull()
        if (binder == null) {
            logShowSessionFailure(
                logger,
                "${source}_voice_service_missing",
                logFailures
            ) { "$source: 无法取得 voiceinteraction binder" }
            return null
        }

        return runCatching {
            val stubClass = Class.forName("com.android.internal.app.IVoiceInteractionManagerService\$Stub")
            val asInterfaceMethod = stubClass.getDeclaredMethod("asInterface", IBinder::class.java)
            asInterfaceMethod.invoke(null, binder)
        }.getOrElse { throwable ->
            logShowSessionFailure(
                logger,
                "${source}_voice_service_as_interface_failed",
                logFailures
            ) {
                "$source: 解析 IVoiceInteractionManagerService 失败，type=${throwable.safeLogType()}"
            }
            null
        }
    }

    fun logShowSessionFailure(
        logger: ModuleLogger,
        key: String,
        logFailures: Boolean,
        message: () -> String
    ) {
        if (!logFailures) return
        logger.warnThrottled(key, message = message)
    }

    private fun isKeyguardLocked(context: Context): Boolean =
        runCatching {
            val keyguardManager = context.getSystemService(KeyguardManager::class.java)
            keyguardManager?.isKeyguardLocked == true
        }.getOrDefault(false)
}
