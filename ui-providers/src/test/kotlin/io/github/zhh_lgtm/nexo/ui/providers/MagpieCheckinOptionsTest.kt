package io.github.zhh_lgtm.nexo.ui.providers

import org.junit.Assert.assertEquals
import org.junit.Test

class MagpieCheckinOptionsTest {
    @Test
    fun stableKeyUsesUidBeforeUser() {
        assertEquals("workbuddy|UID-1", magpieCheckinAccountKey("WorkBuddy", " UID-1 ", "User"))
    }

    @Test
    fun stableKeyNormalizesUserWhenUidMissing() {
        assertEquals("qoder|user@example.com", magpieCheckinAccountKey("QODER", "", " User@Example.com "))
    }
}
