package io.github.mangi.nexo.agent.model

import android.content.ComponentCallbacks2
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("DEPRECATION")
class LocalModelMemoryTrimPolicyTest {
    @Test
    fun classifiesCriticalBackgroundAndUiHiddenLevelsSeparately() {
        assertFalse(LocalModelMemoryTrimPolicy.isCritical(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertTrue(LocalModelMemoryTrimPolicy.isCritical(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
        assertTrue(LocalModelMemoryTrimPolicy.isCritical(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
        assertTrue(LocalModelMemoryTrimPolicy.isCritical(ComponentCallbacks2.TRIM_MEMORY_COMPLETE + 1))

        assertFalse(LocalModelMemoryTrimPolicy.isBackgroundTrim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertTrue(LocalModelMemoryTrimPolicy.isUiHidden(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertTrue(LocalModelMemoryTrimPolicy.isBackgroundOrUiHidden(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertTrue(LocalModelMemoryTrimPolicy.isBackgroundTrim(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertTrue(LocalModelMemoryTrimPolicy.isBackgroundOrUiHidden(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
    }
}
