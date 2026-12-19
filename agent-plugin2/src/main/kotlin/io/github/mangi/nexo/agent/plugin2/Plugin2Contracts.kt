package io.github.mangi.nexo.agent.plugin2

open class Plugin2InvocationDenied(
    message: String,
    val code: String = "PLUGIN2_INVOCATION_DENIED",
) : IllegalStateException(message)

class Plugin2CallUnconfirmed(cause: Exception) :
    java.io.IOException("插件操作未取得确认回执", cause)

fun requirePlugin2InvocationRecord(
    current: Plugin2Record?,
    expected: Plugin2Record?,
    safeMode: Boolean,
): Plugin2Record {
    if (safeMode) throw Plugin2InvocationDenied("安全模式已开启，已暂停执行所有第三方插件", "PLUGIN2_SAFE_MODE")
    val record = current ?: throw Plugin2InvocationDenied("插件未安装", "PLUGIN2_NOT_INSTALLED")
    if (!record.enabled) throw Plugin2InvocationDenied("插件已禁用：${record.id}", "PLUGIN2_DISABLED")
    record.trippedReason?.let { throw Plugin2InvocationDenied("插件已熔断：$it", "PLUGIN2_CIRCUIT_OPEN") }
    if (!record.approved || !record.isOperational(safeMode)) {
        throw Plugin2InvocationDenied("插件尚未获得执行批准", "PLUGIN2_APPROVAL_REQUIRED")
    }
    if (expected != null && (record.id != expected.id || record.installDir != expected.installDir ||
            record.version != expected.version || record.installedAt != expected.installedAt || record.updatedAt != expected.updatedAt)) {
        throw Plugin2InvocationDenied("插件安装或批准已变化，请重新发起调用", "PLUGIN2_INSTALLATION_CHANGED")
    }
    return record
}
