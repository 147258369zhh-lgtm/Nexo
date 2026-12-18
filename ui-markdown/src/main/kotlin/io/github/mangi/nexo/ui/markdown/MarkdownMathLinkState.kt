package io.github.mangi.nexo.ui.markdown

/** Tracks inline Markdown destinations shared by streaming and finished math recognition. */
class MarkdownMathLinkState {
    private var labelDepth = 0
    private var labelEnd = -1
    private var destinationDepth = 0
    val inDestination: Boolean get() = destinationDepth > 0

    fun observeLabel(char: Char, index: Int) {
        when (char) {
            '[' -> labelDepth++
            ']' -> if (labelDepth > 0) { labelDepth--; labelEnd = index }
        }
    }

    fun enterDestination(index: Int): Boolean {
        if (labelEnd < 0 || labelEnd != index - 1) return false
        destinationDepth = 1
        return true
    }

    fun advanceDestination(char: Char): Int {
        when (char) {
            '\\' -> return 2
            '(' -> destinationDepth++
            ')' -> destinationDepth--
        }
        return 1
    }

    fun reset() {
        labelDepth = 0
        labelEnd = -1
        destinationDepth = 0
    }
}
