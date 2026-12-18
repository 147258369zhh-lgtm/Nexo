package io.github.mangi.nexo.ui.markdown

import androidx.collection.LruCache
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight

@Immutable
data class CodeHighlightPalette(
    val keyword: Color,
    val string: Color,
    val number: Color,
    val comment: Color,
    val function: Color,
    val type: Color,
)

private data class CodeHighlightCacheKey(
    val source: String,
    val language: String?,
    val palette: CodeHighlightPalette,
)

private val codeHighlightCache = LruCache<CodeHighlightCacheKey, AnnotatedString>(96)

fun clearCodeHighlightCache() {
    codeHighlightCache.evictAll()
}

fun peekHighlightedCode(
    source: String,
    language: String?,
    palette: CodeHighlightPalette,
): AnnotatedString? {
    if (source.isEmpty() || language.isNullOrBlank()) return AnnotatedString(source)
    return codeHighlightCache.get(CodeHighlightCacheKey(source, language, palette))
}

fun highlightCodeCached(
    source: String,
    language: String?,
    palette: CodeHighlightPalette,
): AnnotatedString {
    if (source.isEmpty() || language.isNullOrBlank()) return AnnotatedString(source)
    val key = CodeHighlightCacheKey(source, language, palette)
    codeHighlightCache.get(key)?.let { return it }
    return highlightCode(source, language, palette).also { codeHighlightCache.put(key, it) }
}

fun cacheHighlightedCode(
    source: String,
    language: String?,
    palette: CodeHighlightPalette,
    highlighted: AnnotatedString,
) {
    if (source.isEmpty() || language.isNullOrBlank() || highlighted.text != source) return
    codeHighlightCache.put(CodeHighlightCacheKey(source, language, palette), highlighted)
}

/**
 * Reuses already-computed prefix [SpanStyle]s while a large streaming code block grows,
 * keeping newly arrived characters immediately visible without stalling or flashing monochrome.
 */
fun overlayPrefixHighlight(
    sourceText: String,
    previous: AnnotatedString?,
): AnnotatedString {
    if (previous == null || previous.spanStyles.isEmpty()) return AnnotatedString(sourceText)
    val prevText = previous.text
    if (prevText.isEmpty() || prevText.length > sourceText.length || !sourceText.startsWith(prevText)) {
        return AnnotatedString(sourceText)
    }
    if (prevText.length == sourceText.length) return previous
    return AnnotatedString(text = sourceText, spanStyles = previous.spanStyles)
}

private val DIFF_LANGUAGES = setOf("diff", "patch")
private val MARKUP_LANGUAGES = setOf("html", "xml", "svg")
private val CASE_INSENSITIVE_LANGUAGES = setOf("sql", "dockerfile", "powershell")
private val NO_BLOCK_COMMENT_LANGUAGES = setOf("python", "ruby", "yaml", "bash", "toml", "ini", "dockerfile", "powershell", "makefile")
private val NO_TYPE_HIGHLIGHT_LANGUAGES = setOf("bash", "yaml", "toml", "ini", "sql", "css", "dockerfile", "makefile")
private val DIFF_REMOVED_COLOR = Color(0xFFD85050)

private val LANGUAGE_ALIASES = mapOf(
    "kt" to "kotlin", "kts" to "kotlin",
    "js" to "javascript", "mjs" to "javascript", "cjs" to "javascript",
    "ts" to "typescript", "mts" to "typescript",
    "py" to "python", "python3" to "python",
    "c++" to "cpp", "cc" to "cpp", "cxx" to "cpp", "hpp" to "cpp", "h" to "c",
    "rs" to "rust", "golang" to "go",
    "rb" to "ruby",
    "sh" to "bash", "shell" to "bash", "zsh" to "bash",
    "yml" to "yaml",
    "cs" to "csharp", "c#" to "csharp",
    "ps1" to "powershell", "pwsh" to "powershell",
    "htm" to "html", "xhtml" to "html",
    "scss" to "css", "sass" to "css", "less" to "css",
    "docker" to "dockerfile",
    "gradle" to "groovy",
    "proto" to "protobuf",
    "gql" to "graphql",
    "make" to "makefile", "mk" to "makefile",
    "conf" to "ini", "cfg" to "ini", "properties" to "ini",
)

private fun canonicalLanguage(language: String): String {
    val raw = language.lowercase().trim().substringBefore(' ').substringBefore('{')
    return LANGUAGE_ALIASES[raw] ?: raw
}

/**
 * Lightweight lexical highlighting for all common languages in chat answers.
 * Works directly on parsed text so selection, copy and streaming remain lossless.
 */
fun highlightCode(
    source: String,
    language: String?,
    palette: CodeHighlightPalette,
): AnnotatedString {
    if (source.isEmpty() || language.isNullOrBlank()) return AnnotatedString(source)
    val normalized = canonicalLanguage(language)
    if (normalized in DIFF_LANGUAGES) return highlightDiff(source, palette)
    if (normalized in MARKUP_LANGUAGES) return highlightMarkup(source, palette)
    val keywords = KEYWORDS[normalized] ?: return AnnotatedString(source)
    val lineComment = LINE_COMMENTS[normalized]
    val blockComment = normalized !in NO_BLOCK_COMMENT_LANGUAGES
    val highlightTypes = normalized !in NO_TYPE_HIGHLIGHT_LANGUAGES
    val caseInsensitive = normalized in CASE_INSENSITIVE_LANGUAGES
    val isRust = normalized == "rust"
    val commentStyle = SpanStyle(color = palette.comment)
    val stringStyle = SpanStyle(color = palette.string)
    val numberStyle = SpanStyle(color = palette.number)
    val keywordStyle = SpanStyle(color = palette.keyword, fontWeight = FontWeight.Medium)
    val typeStyle = SpanStyle(color = palette.type)
    val functionStyle = SpanStyle(color = palette.function)
    val builder = AnnotatedString.Builder(source)
    var index = 0
    val len = source.length
    while (index < len) {
        val char = source[index]
        if (lineComment != null && source.startsWith(lineComment, index)) {
            val end = source.indexOf('\n', index).let { if (it < 0) len else it }
            builder.addStyle(commentStyle, index, end)
            index = end
            continue
        }
        if (blockComment && char == '/' && index + 1 < len && source[index + 1] == '*') {
            val end = source.indexOf("*/", index + 2).let { if (it < 0) len else it + 2 }
            builder.addStyle(commentStyle, index, end)
            index = end
            continue
        }
        // Rust lifetime tokens like `'a`, `'static`, `'_` must not be parsed as unclosed strings.
        if (isRust && char == '\'' && isRustLifetime(source, index)) {
            var end = index + 1
            while (end < len && (source[end].isLetterOrDigit() || source[end] == '_')) end += 1
            builder.addStyle(typeStyle, index, end)
            index = end
            continue
        }
        if (char == '"' || char == '\'' || char == '`') {
            val end = stringEnd(source, index, char)
            builder.addStyle(stringStyle, index, end)
            index = end
            continue
        }
        if (char.isDigit() && (index == 0 || !source[index - 1].isLetterOrDigit() && source[index - 1] != '_')) {
            var end = index + 1
            while (end < len && (source[end].isLetterOrDigit() || source[end] == '.' || source[end] == '_' || source[end] == 'x' || source[end] == 'X')) end += 1
            builder.addStyle(numberStyle, index, end)
            index = end
            continue
        }
        if (char.isLetter() || char == '_' || (normalized == "css" && char == '@') || (normalized == "powershell" && char == '$')) {
            var end = index + 1
            while (end < len && (source[end].isLetterOrDigit() || source[end] == '_' || (normalized == "css" && source[end] == '-'))) end += 1
            val word = source.substring(index, end)
            val lookup = if (caseInsensitive) word.uppercase() else word
            val style = when {
                lookup in keywords -> keywordStyle
                normalized == "yaml" && end < len && source[end] == ':' -> typeStyle
                normalized == "css" && end < len && source[end] == ':' -> functionStyle
                normalized == "powershell" && char == '$' -> typeStyle
                highlightTypes && char.isUpperCase() -> typeStyle
                end < len && source[end] == '(' -> functionStyle
                else -> null
            }
            if (style != null) builder.addStyle(style, index, end)
            index = end
            continue
        }
        index += 1
    }
    return builder.toAnnotatedString()
}

private fun highlightDiff(source: String, palette: CodeHighlightPalette): AnnotatedString {
    val result = AnnotatedString.Builder(source)
    val headerStyle = SpanStyle(color = palette.keyword, background = palette.keyword.copy(alpha = .13f))
    val addedStyle = SpanStyle(color = palette.string, background = palette.string.copy(alpha = .13f))
    val removedStyle = SpanStyle(color = DIFF_REMOVED_COLOR, background = DIFF_REMOVED_COLOR.copy(alpha = .13f))
    var start = 0
    val len = source.length
    while (start < len) {
        val nl = source.indexOf('\n', start)
        val rawEnd = if (nl < 0) len else nl
        val lineEnd = if (rawEnd > start && source[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
        if (lineEnd > start) {
            val style = when {
                source.startsWith("+++", start) || source.startsWith("---", start) || source.startsWith("@@", start) -> headerStyle
                source[start] == '+' -> addedStyle
                source[start] == '-' -> removedStyle
                else -> null
            }
            if (style != null) result.addStyle(style, start, lineEnd)
        }
        if (nl < 0) break
        start = nl + 1
    }
    return result.toAnnotatedString()
}

private fun highlightMarkup(source: String, palette: CodeHighlightPalette): AnnotatedString {
    val builder = AnnotatedString.Builder(source)
    val commentStyle = SpanStyle(color = palette.comment)
    val tagStyle = SpanStyle(color = palette.keyword, fontWeight = FontWeight.Medium)
    val attrStyle = SpanStyle(color = palette.type)
    val stringStyle = SpanStyle(color = palette.string)
    var index = 0
    val len = source.length
    while (index < len) {
        if (source.startsWith("<!--", index)) {
            val end = source.indexOf("-->", index + 4).let { if (it < 0) len else it + 3 }
            builder.addStyle(commentStyle, index, end)
            index = end
            continue
        }
        if (source[index] == '<' && index + 1 < len && (source[index + 1].isLetter() || source[index + 1] == '/' || source[index + 1] == '!')) {
            val close = source.indexOf('>', index + 1).let { if (it < 0) len else it + 1 }
            var cursor = index + 1
            if (cursor < close && (source[cursor] == '/' || source[cursor] == '!')) cursor++
            val nameStart = cursor
            while (cursor < close && (source[cursor].isLetterOrDigit() || source[cursor] == '-' || source[cursor] == ':')) cursor++
            if (cursor > nameStart) builder.addStyle(tagStyle, index, cursor)
            while (cursor < close) {
                val c = source[cursor]
                if (c == '"' || c == '\'') {
                    val strEnd = stringEnd(source, cursor, c).coerceAtMost(close)
                    builder.addStyle(stringStyle, cursor, strEnd)
                    cursor = strEnd
                } else if (c.isLetter() || c == '_' || c == ':') {
                    val aStart = cursor
                    while (cursor < close && (source[cursor].isLetterOrDigit() || source[cursor] in setOf('-', '_', ':'))) cursor++
                    if (cursor < close && source[cursor] == '=') builder.addStyle(attrStyle, aStart, cursor)
                } else {
                    cursor++
                }
            }
            index = close
            continue
        }
        index++
    }
    return builder.toAnnotatedString()
}

private fun isRustLifetime(source: String, quoteIndex: Int): Boolean {
    val next = quoteIndex + 1
    if (next >= source.length) return false
    val first = source[next]
    if (!(first.isLetter() || first == '_')) return false
    var end = next + 1
    while (end < source.length && (source[end].isLetterOrDigit() || source[end] == '_')) end++
    // A char literal like `'a'` closes immediately with `'` after 1 char; a lifetime does not.
    return !(end == quoteIndex + 2 && end < source.length && source[end] == '\'')
}

private fun stringEnd(source: String, start: Int, quote: Char): Int {
    var index = start + 1
    while (index < source.length) {
        if (source[index] == '\\') {
            index = (index + 2).coerceAtMost(source.length)
            continue
        }
        if (source[index] == quote) return index + 1
        index += 1
    }
    return source.length
}

private val LINE_COMMENTS = mapOf(
    "kotlin" to "//", "java" to "//", "javascript" to "//", "typescript" to "//",
    "tsx" to "//", "jsx" to "//", "c" to "//", "cpp" to "//", "rust" to "//",
    "go" to "//", "swift" to "//", "csharp" to "//", "dart" to "//", "php" to "//",
    "groovy" to "//", "protobuf" to "//",
    "sql" to "--",
    "python" to "#", "ruby" to "#", "bash" to "#", "yaml" to "#",
    "toml" to "#", "ini" to "#", "dockerfile" to "#", "powershell" to "#",
    "graphql" to "#", "makefile" to "#",
)

private val JS_KEYWORDS = setOf(
    "const", "let", "var", "function", "return", "if", "else", "for", "while", "do",
    "switch", "case", "default", "break", "continue", "class", "extends", "super", "this",
    "new", "async", "await", "import", "export", "from", "as", "throw", "try", "catch",
    "finally", "typeof", "instanceof", "in", "of", "yield", "true", "false", "null", "undefined",
)

private val TS_KEYWORDS = JS_KEYWORDS + setOf(
    "interface", "type", "enum", "public", "private", "protected", "readonly", "implements",
    "abstract", "namespace", "declare", "keyof", "infer", "never", "unknown", "any", "void",
)

private val KEYWORDS = mapOf(
    "kotlin" to setOf(
        "as", "break", "class", "continue", "data", "do", "else", "false", "for", "fun",
        "if", "in", "interface", "is", "null", "object", "override", "package", "private",
        "protected", "public", "return", "sealed", "super", "this", "throw", "true", "try",
        "typealias", "val", "var", "when", "while", "by", "catch", "constructor", "delegate",
        "dynamic", "field", "file", "finally", "get", "import", "init", "param", "property",
        "receiver", "set", "setparam", "where", "actual", "abstract", "annotation", "companion",
        "const", "crossinline", "expect", "external", "final", "infix", "inline", "inner", "lateinit",
        "noinline", "open", "operator", "out", "reified", "suspend", "tailrec", "vararg",
    ),
    "java" to setOf("class", "interface", "enum", "record", "public", "private", "protected", "static", "final", "abstract", "synchronized", "volatile", "void", "new", "return", "if", "else", "for", "while", "switch", "case", "default", "break", "continue", "try", "catch", "finally", "throw", "throws", "extends", "implements", "package", "import", "this", "super", "true", "false", "null"),
    "javascript" to JS_KEYWORDS,
    "jsx" to JS_KEYWORDS,
    "typescript" to TS_KEYWORDS,
    "tsx" to TS_KEYWORDS,
    "python" to setOf("def", "class", "return", "if", "elif", "else", "for", "while", "break", "continue", "pass", "import", "from", "as", "try", "except", "finally", "raise", "with", "lambda", "yield", "async", "await", "match", "case", "global", "nonlocal", "del", "assert", "True", "False", "None", "in", "is", "not", "and", "or"),
    "rust" to setOf("fn", "let", "mut", "pub", "struct", "enum", "impl", "trait", "type", "const", "static", "use", "mod", "match", "if", "else", "loop", "while", "for", "in", "break", "continue", "return", "async", "await", "move", "ref", "where", "unsafe", "extern", "dyn", "crate", "self", "Self", "super", "true", "false"),
    "go" to setOf("func", "package", "import", "var", "const", "type", "struct", "interface", "map", "chan", "go", "defer", "return", "if", "else", "for", "range", "switch", "case", "default", "select", "break", "continue", "fallthrough", "nil", "true", "false"),
    "swift" to setOf("func", "let", "var", "class", "struct", "enum", "protocol", "extension", "actor", "import", "public", "private", "internal", "fileprivate", "open", "static", "final", "override", "init", "deinit", "return", "if", "else", "guard", "switch", "case", "default", "for", "in", "while", "repeat", "break", "continue", "try", "catch", "throw", "throws", "async", "await", "self", "Self", "super", "nil", "true", "false"),
    "ruby" to setOf("def", "end", "class", "module", "if", "elsif", "else", "unless", "case", "when", "while", "until", "for", "in", "do", "begin", "rescue", "ensure", "raise", "return", "yield", "break", "next", "require", "require_relative", "include", "extend", "attr_reader", "attr_writer", "attr_accessor", "self", "nil", "true", "false"),
    "c" to setOf("int", "char", "short", "long", "float", "double", "void", "bool", "unsigned", "signed", "struct", "union", "enum", "typedef", "const", "static", "extern", "volatile", "inline", "return", "if", "else", "for", "while", "do", "switch", "case", "default", "break", "continue", "sizeof", "NULL", "true", "false"),
    "cpp" to setOf("class", "struct", "namespace", "template", "typename", "using", "public", "private", "protected", "virtual", "override", "final", "constexpr", "const", "static", "inline", "explicit", "noexcept", "return", "if", "else", "for", "while", "switch", "case", "break", "continue", "try", "catch", "throw", "auto", "new", "delete", "nullptr", "this", "true", "false"),
    "csharp" to setOf("using", "namespace", "class", "struct", "record", "interface", "enum", "public", "private", "protected", "internal", "static", "readonly", "const", "virtual", "override", "abstract", "sealed", "async", "await", "void", "var", "new", "return", "if", "else", "switch", "case", "default", "for", "foreach", "in", "while", "try", "catch", "finally", "throw", "this", "base", "null", "true", "false"),
    "dart" to setOf("import", "export", "part", "class", "mixin", "enum", "extension", "typedef", "final", "const", "var", "late", "required", "static", "abstract", "extends", "implements", "with", "void", "async", "await", "sync", "yield", "return", "if", "else", "for", "in", "while", "switch", "case", "default", "try", "catch", "on", "finally", "throw", "this", "super", "null", "true", "false"),
    "php" to setOf("function", "class", "interface", "trait", "enum", "namespace", "use", "public", "private", "protected", "static", "final", "readonly", "const", "new", "return", "if", "elseif", "else", "foreach", "as", "for", "while", "switch", "match", "case", "default", "try", "catch", "finally", "throw", "echo", "null", "true", "false"),
    "groovy" to setOf("def", "class", "interface", "trait", "enum", "package", "import", "public", "private", "protected", "static", "final", "return", "if", "else", "for", "in", "while", "switch", "case", "try", "catch", "finally", "new", "true", "false", "null", "plugins", "dependencies", "android", "tasks"),
    "json" to setOf("true", "false", "null"),
    "yaml" to setOf("true", "false", "null", "yes", "no", "on", "off"),
    "toml" to setOf("true", "false"),
    "ini" to setOf("true", "false", "yes", "no"),
    "sql" to setOf("SELECT", "DISTINCT", "FROM", "WHERE", "JOIN", "LEFT", "RIGHT", "INNER", "OUTER", "FULL", "CROSS", "ON", "GROUP", "ORDER", "BY", "HAVING", "INSERT", "INTO", "VALUES", "UPDATE", "SET", "DELETE", "CREATE", "TABLE", "INDEX", "VIEW", "ALTER", "ADD", "DROP", "PRIMARY", "KEY", "FOREIGN", "REFERENCES", "NOT", "NULL", "DEFAULT", "UNIQUE", "CHECK", "CASE", "WHEN", "THEN", "ELSE", "END", "AND", "OR", "IN", "IS", "LIKE", "BETWEEN", "EXISTS", "UNION", "ALL", "AS", "LIMIT", "OFFSET", "ASC", "DESC", "WITH", "RECURSIVE", "BEGIN", "COMMIT", "ROLLBACK"),
    "bash" to setOf("if", "then", "else", "elif", "fi", "for", "while", "until", "do", "done", "case", "esac", "function", "in", "export", "local", "readonly", "declare", "return", "exit", "source", "echo", "printf", "set", "unset", "trap", "true", "false"),
    "powershell" to setOf("FUNCTION", "PARAM", "IF", "ELSEIF", "ELSE", "SWITCH", "FOR", "FOREACH", "WHILE", "DO", "UNTIL", "TRY", "CATCH", "FINALLY", "THROW", "RETURN", "BREAK", "CONTINUE", "IN", "FILTER", "CLASS", "USING", "TRUE", "FALSE", "NULL"),
    "dockerfile" to setOf("FROM", "AS", "RUN", "CMD", "LABEL", "EXPOSE", "ENV", "ADD", "COPY", "ENTRYPOINT", "VOLUME", "USER", "WORKDIR", "ARG", "ONBUILD", "STOPSIGNAL", "HEALTHCHECK", "SHELL"),
    "css" to setOf("@media", "@import", "@keyframes", "@supports", "@layer", "@font-face", "important", "from", "to", "none", "auto", "inherit", "initial", "unset", "flex", "grid", "block", "inline", "absolute", "relative", "fixed", "sticky"),
    "protobuf" to setOf("syntax", "package", "import", "option", "message", "enum", "service", "rpc", "returns", "repeated", "optional", "required", "oneof", "map", "reserved", "true", "false"),
    "graphql" to setOf("query", "mutation", "subscription", "fragment", "on", "type", "interface", "union", "enum", "input", "scalar", "schema", "extend", "implements", "directive", "true", "false", "null"),
    "makefile" to setOf("ifeq", "ifneq", "ifdef", "ifndef", "else", "endif", "include", "export", "unexport", "define", "endef", "override", "vpath", "PHONY"),
)
