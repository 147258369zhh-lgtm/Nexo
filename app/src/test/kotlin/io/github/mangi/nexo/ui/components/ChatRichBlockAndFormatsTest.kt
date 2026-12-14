package io.github.mangi.nexo.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRichBlockAndFormatsTest {
    @Test
    fun classifiesMermaidChartSvgHtmlBlocksAndIgnoresPlainCode() {
        assertEquals(ChatRichBlockKind.MERMAID, classifyRichCodeBlock("mermaid", "graph TD\nA-->B"))
        assertEquals(ChatRichBlockKind.MERMAID, classifyRichCodeBlock("MMD", "sequenceDiagram\nA->>B: hi"))
        assertEquals(ChatRichBlockKind.CHART, classifyRichCodeBlock("echarts", """{"series":[{"type":"bar","data":[1,2]}]}"""))
        assertEquals(ChatRichBlockKind.CHART, classifyRichCodeBlock("chart", """{"type":"pie","labels":["A"],"values":[10]}"""))
        assertEquals(ChatRichBlockKind.SVG, classifyRichCodeBlock("svg", "<svg viewBox=\"0 0 10 10\"></svg>"))
        assertEquals(ChatRichBlockKind.SVG, classifyRichCodeBlock(null, "<svg width=\"100\" height=\"100\"><circle r=\"10\"/></svg>"))
        assertEquals(ChatRichBlockKind.HTML, classifyRichCodeBlock("html", "<div>Hello</div>"))
        assertEquals(ChatRichBlockKind.HTML, classifyRichCodeBlock(null, "<!DOCTYPE html><html><body>Hi</body></html>"))
        assertEquals(ChatRichBlockKind.THREE_D, classifyRichCodeBlock("threejs", "const scene = new THREE.Scene();"))
        assertEquals(ChatRichBlockKind.THREE_D, classifyRichCodeBlock("webgl", "const gl = canvas.getContext('webgl');"))
        assertEquals(ChatRichBlockKind.THREE_D, classifyRichCodeBlock("glsl", "void main() { gl_FragColor = vec4(1.0); }"))

        assertNull(classifyRichCodeBlock("kotlin", "fun main() = println(1)"))
        assertNull(classifyRichCodeBlock("json", """{"ok":true}"""))
        assertNull(classifyRichCodeBlock("mermaid", "   "))
    }

    @Test
    fun formatsReplyDurationAndTokenSpeedCleanly() {
        assertEquals("3.2s · 46.8 tok/s", formatReplyMetrics(3_200L, 46.84))
        assertEquals("1m 12s · 25.0 tok/s", formatReplyMetrics(72_000L, 25.0))
        assertEquals("1.5s", formatReplyMetrics(1_500L, null))
        assertNull(formatReplyMetrics(null, 40.0))
        assertNull(formatReplyMetrics(0L, 40.0))
    }

    @Test
    fun classifiesPdfAndOfficeDocumentsForNativePreviewAndWpsHandoff() {
        assertEquals(DocumentCardKind.PDF, classifyDocumentKind("application/pdf", "report.pdf"))
        assertFalse(isOfficeDocumentKind(DocumentCardKind.PDF))

        assertEquals(DocumentCardKind.WORD, classifyDocumentKind("application/octet-stream", "contract.docx"))
        assertEquals(DocumentCardKind.WORD, classifyDocumentKind("application/octet-stream", "notes.wps"))
        assertEquals(DocumentCardKind.EXCEL, classifyDocumentKind("application/octet-stream", "budget.xlsx"))
        assertEquals(DocumentCardKind.EXCEL, classifyDocumentKind("application/octet-stream", "sheet.et"))
        assertEquals(DocumentCardKind.PPT, classifyDocumentKind("application/octet-stream", "deck.pptx"))
        assertEquals(DocumentCardKind.PPT, classifyDocumentKind("application/octet-stream", "slides.dps"))

        assertTrue(isOfficeDocumentKind(DocumentCardKind.WORD))
        assertTrue(isOfficeDocumentKind(DocumentCardKind.EXCEL))
        assertTrue(isOfficeDocumentKind(DocumentCardKind.PPT))

        assertEquals(DocumentCardKind.GENERIC, classifyDocumentKind("text/plain", "readme.txt"))
        assertFalse(isOfficeDocumentKind(DocumentCardKind.GENERIC))
    }

    @Test
    fun buildsEscapedOfflinePreviewHtmlForMermaidAndCharts() {
        val mermaidHtml = buildRichPreviewHtml(
            ChatRichBlockKind.MERMAID,
            "graph LR\nA[Start] --> B[</script>`End`]",
            dark = true,
            primaryHex = "#3B82F6",
            onSurfaceHex = "#FFFFFF",
            bgHex = "#14161B",
        )
        assertTrue(mermaidHtml.contains(MERMAID_LIBRARY))
        assertTrue(mermaidHtml.contains(MERMAID_BOOTSTRAP))
        assertTrue(mermaidHtml.contains("default-src 'none'"))
        assertTrue(mermaidHtml.contains("B[&lt;/script&gt;"))
        assertTrue(isMermaidDocumentUrl(MERMAID_DOCUMENT_URL))
        assertTrue(isMermaidDocumentUrl("$MERMAID_DOCUMENT_URL?v=1"))
        assertFalse(isMermaidDocumentUrl("https://nexo-preview.invalid/index.html"))
        assertEquals(MERMAID_LIBRARY, mermaidAsset("$MERMAID_ORIGIN/$MERMAID_LIBRARY"))
        assertEquals(MERMAID_BOOTSTRAP, mermaidAsset("$MERMAID_ORIGIN/$MERMAID_BOOTSTRAP?v=1"))
        assertNull(mermaidAsset("https://other.invalid/$MERMAID_LIBRARY"))
        assertNull(mermaidAsset("$MERMAID_ORIGIN/other.js"))
        assertFalse(mermaidHtml.contains("B[</script>"))

        val chartHtml = buildRichPreviewHtml(
            ChatRichBlockKind.CHART,
            """{"title":"Sales","labels":["Q1","Q2"],"series":[{"type":"bar","data":[10,20]}]}""",
            dark = false,
            primaryHex = "#2563EB",
            onSurfaceHex = "#111827",
            bgHex = "#FFFFFF",
        )
        assertTrue(chartHtml.contains("JSON.parse"))
        assertTrue(chartHtml.contains("Sales"))

        val threeHtml = buildRichPreviewHtml(
            ChatRichBlockKind.THREE_D,
            "const scene = new THREE.Scene();",
            dark = true,
            primaryHex = "#3B82F6",
            onSurfaceHex = "#FFFFFF",
            bgHex = "#14161B",
            language = "threejs",
        )
        assertTrue(threeHtml.contains("${OfflineWebLibInterceptor.LOCAL_ORIGIN}/three.min.js"))
        assertTrue(threeHtml.contains("${OfflineWebLibInterceptor.LOCAL_ORIGIN}/OrbitControls.js"))

        val glslHtml = buildRichPreviewHtml(
            ChatRichBlockKind.THREE_D,
            "void mainImage(out vec4 fragColor, in vec2 fragCoord) { fragColor = vec4(1.0); }",
            dark = true,
            primaryHex = "#3B82F6",
            onSurfaceHex = "#FFFFFF",
            bgHex = "#14161B",
            language = "glsl",
        )
        assertTrue(glslHtml.contains("mainImage"))
        assertTrue(glslHtml.contains("getContext('webgl'"))
    }
}
