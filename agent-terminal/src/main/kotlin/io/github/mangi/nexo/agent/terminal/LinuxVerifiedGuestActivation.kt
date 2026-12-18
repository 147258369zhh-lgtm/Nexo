package io.github.mangi.nexo.agent.terminal

/** Stage and destination must be on the guest filesystem so each rename is atomic. */
fun linuxVerifiedGuestActivation(
    scratch: String,
    replacements: List<Pair<String, String>>,
    verify: String,
    marker: Pair<String, String>? = null,
): String = buildString {
    appendLine("set -e")
    appendLine("nexo_txn=$(mktemp -d ${shellQuote("$scratch/.activate.XXXXXX")})")
    appendLine("nexo_committed=0")
    appendLine("nexo_exists() { [ -e \"${'$'}1\" ] || [ -L \"${'$'}1\" ]; }")
    appendLine("nexo_finish() {")
    appendLine("  nexo_rc=${'$'}?; trap - EXIT HUP INT TERM; set +e")
    appendLine("  nexo_restore=0")
    appendLine("  if [ \"${'$'}nexo_committed\" = 0 ]; then")
    val changes = replacements + listOfNotNull(marker)
    changes.withIndex().reversed().forEach { (index, pair) ->
        val (source, destination) = pair
        val backup = "\"${'$'}nexo_txn/$index.old\""
        appendLine("    if [ -f \"${'$'}nexo_txn/$index.started\" ]; then")
        appendLine("      if nexo_exists $backup; then")
        appendLine("        rm -rf ${shellQuote(destination)} && mv -T -- $backup ${shellQuote(destination)} || nexo_restore=1")
        appendLine("      elif ! nexo_exists ${shellQuote(source)}; then")
        appendLine("        rm -rf ${shellQuote(destination)} || nexo_restore=1")
        appendLine("      fi")
        appendLine("    fi")
    }
    appendLine("  fi")
    appendLine("  if [ \"${'$'}nexo_restore\" = 0 ]; then rm -rf \"${'$'}nexo_txn\"; else echo 'Rollback failed; previous files retained' >&2; fi")
    appendLine("  exit \"${'$'}nexo_rc\"")
    appendLine("}")
    appendLine("trap nexo_finish EXIT")
    appendLine("trap 'exit 130' HUP INT TERM")
    fun replace(index: Int, source: String, destination: String) {
        appendLine("nexo_exists ${shellQuote(source)} || exit 76")
        appendLine(": > \"${'$'}nexo_txn/$index.started\"")
        appendLine("if nexo_exists ${shellQuote(destination)}; then mv -T -- ${shellQuote(destination)} \"${'$'}nexo_txn/$index.old\" || exit 76; fi")
        appendLine("mv -T -- ${shellQuote(source)} ${shellQuote(destination)} || exit 76")
    }
    replacements.forEachIndexed { index, (source, destination) -> replace(index, source, destination) }
    appendLine(verify)
    marker?.let { (source, destination) -> replace(replacements.size, source, destination) }
    appendLine("nexo_committed=1")
}
