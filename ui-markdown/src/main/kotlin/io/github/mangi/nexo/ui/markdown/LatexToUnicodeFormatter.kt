package io.github.mangi.nexo.ui.markdown

/**
 * Converts the LaTeX subset commonly emitted by chat models into readable Unicode.
 * Block formulas retain their source for copying; this formatter is for display and for
 * inline formulas that must remain in the same paragraph as surrounding text.
 */
object LatexToUnicodeFormatter {
    private val commandMap = mapOf(
        "\\alpha" to "α", "\\beta" to "β", "\\gamma" to "γ", "\\delta" to "δ",
        "\\epsilon" to "ε", "\\varepsilon" to "ε", "\\zeta" to "ζ", "\\eta" to "η",
        "\\theta" to "θ", "\\vartheta" to "ϑ", "\\iota" to "ι", "\\kappa" to "κ",
        "\\lambda" to "λ", "\\mu" to "μ", "\\nu" to "ν", "\\xi" to "ξ",
        "\\pi" to "π", "\\rho" to "ρ", "\\sigma" to "σ", "\\tau" to "τ",
        "\\upsilon" to "υ", "\\phi" to "φ", "\\varphi" to "φ", "\\chi" to "χ",
        "\\psi" to "ψ", "\\omega" to "ω", "\\Gamma" to "Γ", "\\Delta" to "Δ",
        "\\Theta" to "Θ", "\\Lambda" to "Λ", "\\Xi" to "Ξ", "\\Pi" to "Π",
        "\\Sigma" to "Σ", "\\Phi" to "Φ", "\\Psi" to "Ψ", "\\Omega" to "Ω",
        "\\sum" to "Σ", "\\prod" to "∏", "\\int" to "∫", "\\iint" to "∬",
        "\\iiint" to "∭", "\\oint" to "∮", "\\partial" to "∂", "\\nabla" to "∇",
        "\\infty" to "∞", "\\pm" to "±", "\\mp" to "∓", "\\times" to "×",
        "\\div" to "÷", "\\cdot" to "·", "\\ast" to "∗", "\\approx" to "≈",
        "\\neq" to "≠", "\\ne" to "≠", "\\equiv" to "≡", "\\leq" to "≤",
        "\\le" to "≤", "\\geq" to "≥", "\\ge" to "≥", "\\ll" to "≪",
        "\\gg" to "≫", "\\in" to "∈", "\\notin" to "∉", "\\subset" to "⊂",
        "\\supset" to "⊃", "\\subseteq" to "⊆", "\\supseteq" to "⊇",
        "\\cup" to "∪", "\\cap" to "∩", "\\forall" to "∀", "\\exists" to "∃",
        "\\to" to "→", "\\top" to "⊤", "\\rightarrow" to "→", "\\leftarrow" to "←",
        "\\leftrightarrow" to "↔", "\\Rightarrow" to "⇒", "\\Leftarrow" to "⇐",
        "\\Leftrightarrow" to "⇔", "\\perp" to "⊥", "\\parallel" to "∥",
        "\\angle" to "∠", "\\triangle" to "△", "\\degree" to "°",
        "\\ldots" to "…", "\\cdots" to "⋯", "\\vdots" to "⋮", "\\ddots" to "⋱",
        "\\quad" to "  ", "\\qquad" to "    ", "\\," to " ", "\\:" to " ",
        "\\;" to " ", "\\!" to "", "\\left" to "", "\\right" to "",
    )

    private const val ESCAPED_LBRACE = '\uE000'
    private const val ESCAPED_RBRACE = '\uE001'
    private val COMMAND_TOKEN_REGEX = Regex("""\\(?:[A-Za-z]+|[,:;!])""")
    private val REMAINING_COMMAND_REGEX = Regex("""\\[A-Za-z]+\s*""")
    private val BRACES_REGEX = Regex("""[{}]""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val BRACED_SUPERSCRIPT_REGEX = Regex("""\^\{([0-9A-Za-z+\-=()]+)\}""")
    private val BRACED_SUBSCRIPT_REGEX = Regex("""_\{([0-9A-Za-z+\-=()]+)\}""")
    private val UNBRACED_SUPERSCRIPT_REGEX = Regex("""\^(-?[0-9]+|[A-Za-z])""")
    private val UNBRACED_SUBSCRIPT_REGEX = Regex("""_(-?[0-9]+|[A-Za-z])""")
    private val SINGLE_ARG_COMMANDS = setOf("\\sqrt", "\\text", "\\mathrm", "\\mathbf")

    fun format(source: String): String =
        formatInternal(source)
            .replace(ESCAPED_LBRACE, '{')
            .replace(ESCAPED_RBRACE, '}')

    private fun formatInternal(source: String): String {
        var value = source.trim()
        if (value.isEmpty()) return ""
        if ('\\' in value) {
            value = replaceGroupCommand(value, "\\frac") { numerator, denominator ->
                "(${formatInternal(numerator)})/(${formatInternal(denominator)})"
            }
            value = replaceGroupCommand(value, "\\dfrac") { numerator, denominator ->
                "(${formatInternal(numerator)})/(${formatInternal(denominator)})"
            }
            value = replaceGroupCommand(value, "\\tfrac") { numerator, denominator ->
                "${formatInternal(numerator)}/${formatInternal(denominator)}"
            }
            value = replaceGroupCommand(value, "\\sqrt") { radicand, _ -> "√(${formatInternal(radicand)})" }
            value = replaceGroupCommand(value, "\\text") { text, _ -> formatInternal(text) }
            value = replaceGroupCommand(value, "\\mathrm") { text, _ -> formatInternal(text) }
            value = replaceGroupCommand(value, "\\mathbf") { text, _ -> formatInternal(text) }
            if ("\\begin{" in value) value = stripEnvironmentWrappers(value)
            // Replace LaTeX linebreaks and escaped literal braces before command lookup so
            // sequences like `a\\\alpha` split cleanly and `\{` / `\}` survive brace stripping.
            value = value
                .replace("\\\\", "\n")
                .replace("\\{", ESCAPED_LBRACE.toString())
                .replace("\\}", ESCAPED_RBRACE.toString())
            if ('\\' in value) {
                value = COMMAND_TOKEN_REGEX.replace(value) { match ->
                    commandMap[match.value] ?: match.value
                }
            }
            if ('\\' in value) value = value.replace(REMAINING_COMMAND_REGEX, "")
        }
        val scripted = applyScripts(value)
        val unbraced = if ('{' in scripted || '}' in scripted) scripted.replace(BRACES_REGEX, "") else scripted
        return unbraced
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    private fun replaceGroupCommand(
        input: String,
        command: String,
        transform: (String, String) -> String,
    ): String {
        var value = input
        var start = value.indexOf(command)
        while (start >= 0) {
            val afterCommand = start + command.length
            if (afterCommand < value.length && value[afterCommand].isLetter()) {
                start = value.indexOf(command, afterCommand)
                continue
            }
            var cursor = skipWhitespace(value, afterCommand)
            if (command == "\\sqrt" && cursor < value.length && value[cursor] == '[') {
                val closeBracket = value.indexOf(']', cursor + 1)
                if (closeBracket < 0) break
                cursor = skipWhitespace(value, closeBracket + 1)
            }
            if (cursor >= value.length || value[cursor] != '{') {
                start = value.indexOf(command, afterCommand)
                continue
            }
            val firstOpen = cursor
            val firstClose = matchingBrace(value, firstOpen) ?: break
            val first = value.substring(firstOpen + 1, firstClose)
            val isSingleArg = command in SINGLE_ARG_COMMANDS
            val replacement: String
            if (!isSingleArg) {
                val secondOpen = skipWhitespace(value, firstClose + 1)
                if (secondOpen >= value.length || value[secondOpen] != '{') {
                    start = value.indexOf(command, firstClose + 1)
                    continue
                }
                val secondClose = matchingBrace(value, secondOpen) ?: break
                val second = value.substring(secondOpen + 1, secondClose)
                replacement = transform(first, second)
                value = value.replaceRange(start, secondClose + 1, replacement)
            } else {
                replacement = transform(first, "")
                value = value.replaceRange(start, firstClose + 1, replacement)
            }
            start = value.indexOf(command, start + replacement.length)
        }
        return value
    }

    private fun skipWhitespace(value: String, from: Int): Int {
        var index = from
        while (index < value.length && value[index].isWhitespace()) index += 1
        return index
    }

    private fun matchingBrace(value: String, open: Int): Int? {
        var depth = 0
        for (index in open until value.length) {
            val ch = value[index]
            if ((ch == '{' || ch == '}') && isEscaped(value, index)) continue
            when (ch) {
                '{' -> depth += 1
                '}' -> {
                    depth -= 1
                    if (depth == 0) return index
                }
            }
        }
        return null
    }

    private fun isEscaped(value: String, index: Int): Boolean {
        var backslashes = 0
        var cursor = index - 1
        while (cursor >= 0 && value[cursor] == '\\') {
            backslashes += 1
            cursor -= 1
        }
        return (backslashes and 1) == 1
    }

    /**
     * Android's ICU regex parser rejects unmatched braces in several otherwise valid Java
     * patterns. Parse environment wrappers directly so a model-authored matrix or malformed
     * LaTeX fragment can never crash rendering while the response is being displayed.
     */
    private fun stripEnvironmentWrappers(input: String): String {
        var value = input
        var searchFrom = 0
        while (searchFrom < value.length) {
            val begin = value.indexOf("\\begin{", searchFrom)
            if (begin < 0) break
            val beginNameEnd = value.indexOf('}', begin + "\\begin{".length)
            if (beginNameEnd < 0) break
            val environment = value.substring(begin + "\\begin{".length, beginNameEnd)
            val endMarker = "\\end{$environment}"
            val end = value.indexOf(endMarker, beginNameEnd + 1)
            if (end < 0) {
                searchFrom = beginNameEnd + 1
                continue
            }
            val body = value.substring(beginNameEnd + 1, end).replace("\\\\", "\n")
            value = value.replaceRange(begin, end + endMarker.length, body)
            searchFrom = begin + body.length
        }
        return value
    }

    private fun applyScripts(value: String): String {
        var result = value
        if ('^' in result) {
            if ('{' in result) {
                result = BRACED_SUPERSCRIPT_REGEX.replace(result) { match ->
                    match.groupValues[1].map(::superscript).joinToString("")
                }
            }
            if ('^' in result) {
                result = UNBRACED_SUPERSCRIPT_REGEX.replace(result) { match ->
                    match.groupValues[1].map(::superscript).joinToString("")
                }
            }
        }
        if ('_' in result) {
            if ('{' in result) {
                result = BRACED_SUBSCRIPT_REGEX.replace(result) { match ->
                    match.groupValues[1].map(::subscript).joinToString("")
                }
            }
            if ('_' in result) {
                result = UNBRACED_SUBSCRIPT_REGEX.replace(result) { match ->
                    match.groupValues[1].map(::subscript).joinToString("")
                }
            }
        }
        return result
    }

    private fun superscript(char: Char): String = when (char) {
        '0' -> "⁰"; '1' -> "¹"; '2' -> "²"; '3' -> "³"; '4' -> "⁴"
        '5' -> "⁵"; '6' -> "⁶"; '7' -> "⁷"; '8' -> "⁸"; '9' -> "⁹"
        '+' -> "⁺"; '-' -> "⁻"; '=' -> "⁼"; '(' -> "⁽"; ')' -> "⁾"
        'i' -> "ⁱ"; 'n' -> "ⁿ"; else -> char.toString()
    }

    private fun subscript(char: Char): String = when (char) {
        '0' -> "₀"; '1' -> "₁"; '2' -> "₂"; '3' -> "₃"; '4' -> "₄"
        '5' -> "₅"; '6' -> "₆"; '7' -> "₇"; '8' -> "₈"; '9' -> "₉"
        '+' -> "₊"; '-' -> "₋"; '=' -> "₌"; '(' -> "₍"; ')' -> "₎"
        'a' -> "ₐ"; 'e' -> "ₑ"; 'h' -> "ₕ"; 'i' -> "ᵢ"; 'j' -> "ⱼ"; 'k' -> "ₖ"
        'l' -> "ₗ"; 'm' -> "ₘ"; 'n' -> "ₙ"; 'o' -> "ₒ"; 'p' -> "ₚ"; 'r' -> "ᵣ"
        's' -> "ₛ"; 't' -> "ₜ"; 'u' -> "ᵤ"; 'v' -> "ᵥ"; 'x' -> "ₓ"; else -> char.toString()
    }
}
