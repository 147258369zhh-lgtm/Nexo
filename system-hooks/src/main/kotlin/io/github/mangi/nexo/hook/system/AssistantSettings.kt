package io.github.mangi.nexo.hook.system

import android.content.ContentResolver
import android.content.Context
import android.provider.Settings
import io.github.mangi.nexo.config.PowerAssistantTarget
import io.github.mangi.nexo.core.ModuleConfig
import io.github.mangi.nexo.core.ModuleLogger

internal fun updateAssistantSettings(
    context: Context,
    userId: Int,
    binding: AssistantBinding,
    forceRefresh: Boolean,
    logger: ModuleLogger
): Boolean {
    val resolver = context.contentResolver
    var changed = false
    changed = updateSecureString(
        resolver,
        ModuleConfig.SECURE_ASSISTANT,
        binding.componentName,
        userId,
        forceRefresh
    ) || changed
    changed = updateSecureString(
        resolver,
        ModuleConfig.SECURE_VOICE_INTERACTION_SERVICE,
        // Empty means the user explicitly chose an activity-based assistant.
        // Null is uninitialized and initForUser may pick another installed VIS.
        if (binding.target == PowerAssistantTarget.OEM) "" else binding.componentName,
        userId,
        forceRefresh
    ) || changed
    if (changed) {
        logger.debug { "AssistantManager: 已写入 ${binding.displayName} 助理 secure 配置" }
    }
    return changed
}

private fun updateSecureString(
    resolver: ContentResolver,
    key: String,
    targetValue: String?,
    userId: Int,
    forceRefresh: Boolean
): Boolean {
    val currentValue = getSecureStringForUser(resolver, key, userId)
    if (!forceRefresh && currentValue == targetValue) {
        return false
    }
    if (forceRefresh) {
        putSecureStringForUser(resolver, key, null, userId)
    }
    return putSecureStringForUser(resolver, key, targetValue, userId)
}

private fun hasManagedAssistantSettings(context: Context, userId: Int): Boolean {
    val resolver = context.contentResolver
    val assistant = getSecureStringForUser(resolver, ModuleConfig.SECURE_ASSISTANT, userId)
    val voiceInteraction = getSecureStringForUser(
        resolver,
        ModuleConfig.SECURE_VOICE_INTERACTION_SERVICE,
        userId,
    )
    return PowerAssistantTarget.entries.asSequence()
        .mapNotNull(::assistantBindingFor)
        .any { it.componentName == assistant || it.componentName == voiceInteraction }
}

internal fun hasAssistantSettings(
    context: Context,
    userId: Int,
    binding: AssistantBinding,
): Boolean {
    val resolver = context.contentResolver
    return getSecureStringForUser(resolver, ModuleConfig.SECURE_ASSISTANT, userId) ==
        binding.componentName &&
        getSecureStringForUser(
            resolver,
            ModuleConfig.SECURE_VOICE_INTERACTION_SERVICE,
            userId
        ).orEmpty() == if (binding.target == PowerAssistantTarget.OEM) "" else binding.componentName
}

internal fun getSecureStringForUser(
    resolver: ContentResolver,
    key: String,
    userId: Int
): String? =
    runCatching {
        val method = Settings.Secure::class.java.getDeclaredMethod(
            "getStringForUser",
            ContentResolver::class.java,
            String::class.java,
            Int::class.javaPrimitiveType
        )
        method.invoke(null, resolver, key, userId) as? String
    }.getOrNull()

internal fun putSecureStringForUser(
    resolver: ContentResolver,
    key: String,
    value: String?,
    userId: Int
): Boolean =
    runCatching {
        val method = Settings.Secure::class.java.getDeclaredMethod(
            "putStringForUser",
            ContentResolver::class.java,
            String::class.java,
            String::class.java,
            Int::class.javaPrimitiveType
        )
        method.invoke(null, resolver, key, value, userId) as? Boolean ?: false
    }.getOrDefault(false)

internal fun resolveCurrentUserId(): Int =
    runCatching {
        val activityManagerClass = Class.forName("android.app.ActivityManager")
        val method = activityManagerClass.getDeclaredMethod("getCurrentUser")
        method.invoke(null) as Int
    }.getOrDefault(0)
