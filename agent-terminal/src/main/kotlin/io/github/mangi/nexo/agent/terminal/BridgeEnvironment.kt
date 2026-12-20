package io.github.mangi.nexo.agent.terminal

/** Bearer values travel via the environment, then a private pipe across guest env -i. */
internal class BridgeEnvironment(extra: Map<String, String>) {
    private val credentials = extra.filterKeys { it in names }
    val publicValues = extra - names
    val required get() = credentials.isNotEmpty()

    init {
        require(credentials.values.all { it.isNotEmpty() && '\n' !in it && '\r' !in it && '\u0000' !in it })
    }

    fun inject(builder: ProcessBuilder) {
        builder.environment().putAll(credentials)
    }

    // Save the caller's original stdin (including a PTY) before creating the pipe.
    // Android mksh has built-in print, busybox ash/bash/dash have built-in printf.
    fun wrap(launcher: String): String {
        if (!required) return launcher
        val args = credentials.keys.joinToString(" ") { "\"\${$it:?}\"" }
        return "( exec 3<&0; { if [ -n \"\${KSH_VERSION:-}\" ]; then " +
            "for nexo_value in $args; do print -r -- \"\$nexo_value\"; done; " +
            "else printf '%s\\n' $args; fi; } | $launcher )"
    }

    fun guest(): List<String> {
        if (!required) return emptyList()
        val restore = credentials.keys.joinToString("") {
            "IFS= read -r $it || exit 125; [ -n \"\$$it\" ] || exit 125; export $it; "
        }
        return listOf("/bin/sh", "-c", restore + "exec \"\$@\" <&3 3<&-", "nexo-env")
    }

    companion object {
        private val names = setOf("NEXO_CLI_TOKEN", "NEXO_OPENAI_API_KEY", "NEXO_ADB_BRIDGE_TOKEN", "NEXO_GIT_TOKEN", "GH_TOKEN")
    }
}
