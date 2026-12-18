package io.github.mangi.nexo.agent.terminal

/** Root 侧 BusyBox 只能在 su 进程中探测，App 进程通常无权遍历 /data/adb。 */
object AndroidBusyBox {
    private val candidates = listOf(
        "/data/adb/magisk/busybox",
        "/data/adb/ksu/bin/busybox",
        "/data/adb/ap/bin/busybox",
        "/system/xbin/busybox",
        "/system/bin/busybox",
    )

    fun discoveryScript(variable: String = "nexo_busybox"): String {
        require(variable.matches(Regex("[a-z_][a-z0-9_]*"))) { "非法 Shell 变量名" }
        val quotedCandidates = candidates.joinToString(" ") { shellQuote(it) }
        return "$variable=''; " +
            "for nexo_candidate in $quotedCandidates; do " +
            "if [ -x \"${'$'}nexo_candidate\" ]; then $variable=\"${'$'}nexo_candidate\"; break; fi; " +
            "done; " +
            "if [ -z \"${'$'}$variable\" ] && command -v busybox >/dev/null 2>&1; then " +
            "$variable=${'$'}(command -v busybox); fi"
    }

    /**
     * 在 `ASH_STANDALONE=1` BusyBox 环境下绝对不可调用裸 `stat -c %C`：BusyBox `stat` 不实现 `%C`，
     * 会直接把字面量 `"C"` 输出给 `chcon -hR` 导致整棵目录 SELinux 标签损坏。
     * 必须强制优先调用系统绝对路径 `/system/bin/toybox stat -c %C` 并校验 `*:*:*:*` 格式。
     */
    fun readSelinuxContextScript(
        sourceExpr: String,
        fallbackSourceExpr: String? = null,
        variable: String = "nexo_ctx",
    ): String {
        require(variable.matches(Regex("[a-z_][a-z0-9_]*"))) { "非法 Shell 变量名" }
        val fallbackProbe = fallbackSourceExpr?.let {
            " || /system/bin/toybox stat -c %C $it 2>/dev/null || /system/bin/stat -c %C $it 2>/dev/null"
        }.orEmpty()
        return "$variable=${'$'}(/system/bin/toybox stat -c %C $sourceExpr 2>/dev/null || /system/bin/stat -c %C $sourceExpr 2>/dev/null$fallbackProbe || true); " +
            "case \"${'$'}$variable\" in *:*:*:*) ;; *) $variable='' ;; esac"
    }

    fun applySelinuxContextScript(
        targetExpr: String,
        variable: String = "nexo_ctx",
    ): String {
        require(variable.matches(Regex("[a-z_][a-z0-9_]*"))) { "非法 Shell 变量名" }
        return "if [ -n \"${'$'}$variable\" ]; then " +
            "/system/bin/toybox chcon -hR \"${'$'}$variable\" $targetExpr 2>/dev/null || " +
            "/system/bin/chcon -hR \"${'$'}$variable\" $targetExpr 2>/dev/null || " +
            "chcon -hR \"${'$'}$variable\" $targetExpr 2>/dev/null || true; " +
            "else " +
            "/system/bin/restorecon -RF $targetExpr 2>/dev/null || restorecon -RF $targetExpr 2>/dev/null || true; " +
            "fi"
    }
}
