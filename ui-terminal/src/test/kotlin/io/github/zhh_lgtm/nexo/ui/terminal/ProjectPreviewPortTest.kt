package io.github.zhh_lgtm.nexo.ui.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProjectPreviewPortTest {
    @Test fun detectsLastLocalServerUrl() {
        assertEquals(18999, projectPreviewPort("http://localhost:18001\nListening on http://127.0.0.1:18999/"))
        assertEquals(18000, projectPreviewPort("http://0.0.0.0:18000"))
    }

    @Test fun rejectsOtherHostsAndPorts() {
        assertNull(projectPreviewPort("http://example.com:18000 http://127.0.0.1:19000"))
        assertNull(projectPreviewPort("http://127.0.0.1:180001"))
    }
}
