package io.github.mangi.nexo.agent.browser

import org.junit.Assert.assertEquals
import org.junit.Test

class WebViewAssetMimeTypeTest {
    @Test fun browserPreviewsAndPluginsShareTheSameStaticAssetTypes() {
        assertEquals("application/javascript", webViewAssetMimeType("bundle.min.MJS"))
        assertEquals("text/css", webViewAssetMimeType("theme.css"))
        assertEquals("font/woff2", webViewAssetMimeType("main.woff2"))
        assertEquals("image/svg+xml", webViewAssetMimeType("icon.SVG"))
        assertEquals("application/octet-stream", webViewAssetMimeType("unknown"))
        assertEquals("application/octet-stream", webViewAssetMimeType("plain.html.exe"))
    }
}
