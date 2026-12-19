package io.github.mangi.nexo.agent.memory.kb

import java.io.File
import java.io.FilterInputStream
import java.util.zip.ZipFile
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

private const val WORD_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"

internal fun docxToMarkdown(file: File, check: () -> Unit): String = ZipFile(file).use { zip ->
    check()
    val entry = zip.getEntry("word/document.xml") ?: error("缺少 word/document.xml")
    zip.getInputStream(entry).use { rawStream ->
        val bounded = object : FilterInputStream(rawStream) {
            var total = 0L
            override fun read(): Int {
                val v = super.read()
                if (v >= 0 && ++total > 4L * 1024 * 1024) error("DOCX XML 过大")
                return v
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                if (n > 0) {
                    total += n
                    if (total > 4L * 1024 * 1024) error("DOCX XML 过大")
                }
                return n
            }
        }
        val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(bounded, null)
        val out = StringBuilder()
        val para = StringBuilder()
        var headingLevel = 0
        var inText = false
        while (true) {
            check()
            when (parser.nextToken()) {
                XmlPullParser.END_DOCUMENT -> break
                XmlPullParser.DOCDECL -> error("不支持的 XML 声明")
                XmlPullParser.START_TAG -> if (parser.namespace == WORD_NS) when (parser.name) {
                    "p" -> {
                        para.clear()
                        headingLevel = 0
                    }
                    "pStyle" -> {
                        val styleVal = parser.getAttributeValue(WORD_NS, "val").orEmpty().lowercase()
                        headingLevel = when {
                            styleVal.contains("heading1") || styleVal == "1" || styleVal.contains("title") -> 1
                            styleVal.contains("heading2") || styleVal == "2" -> 2
                            styleVal.contains("heading3") || styleVal == "3" -> 3
                            else -> 0
                        }
                    }
                    "t" -> inText = true
                    "tab" -> para.append('\t')
                    "br", "cr" -> para.append('\n')
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> if (inText) para.append(parser.text)
                XmlPullParser.END_TAG -> if (parser.namespace == WORD_NS) when (parser.name) {
                    "t" -> inText = false
                    "p" -> {
                        val line = para.toString().trim()
                        if (line.isNotEmpty()) {
                            if (headingLevel > 0) {
                                out.append("#".repeat(headingLevel)).append(' ').append(line).append("\n\n")
                            } else {
                                out.append(line).append("\n\n")
                            }
                        }
                    }
                }
            }
            if (out.length >= KnowledgeDocumentConverter.LOCAL_MAX_OUTPUT_CHARS) break
        }
        out.toString().trim()
    }
}

internal fun csvToMarkdown(raw: String, delim: Char): String {
    val lines = raw.lineSequence().map(String::trim).filter(String::isNotEmpty).take(300).toList()
    if (lines.isEmpty()) return ""
    val rows = lines.map { line -> line.split(delim).map { it.trim().trim('"').replace("|", "\\|") } }
    val cols = rows.maxOf { it.size }.coerceIn(1, 20)
    return buildString {
        rows.forEachIndexed { idx, row ->
            val padded = List(cols) { c -> row.getOrElse(c) { "" } }
            append("| ").append(padded.joinToString(" | ")).append(" |\n")
            if (idx == 0) {
                append("| ").append(List(cols) { "---" }.joinToString(" | ")).append(" |\n")
            }
        }
    }
}
