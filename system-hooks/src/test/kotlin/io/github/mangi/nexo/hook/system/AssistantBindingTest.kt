package io.github.mangi.nexo.hook.system

import io.github.mangi.nexo.config.PowerAssistantTarget
import io.github.mangi.nexo.core.ModuleConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantBindingTest {
    @Test
    fun `OEM target has no managed assistant binding`() {
        assertNull(assistantBindingFor(PowerAssistantTarget.OEM))
        assertFalse(
            shouldConfigureAssistant(
                autoConfigEnabled = true,
                target = PowerAssistantTarget.OEM,
            ),
        )
    }

    @Test
    fun `Gemini and Nexo use their own packages and components`() {
        val gemini = requireNotNull(assistantBindingFor(PowerAssistantTarget.GEMINI))
        val nexo = requireNotNull(assistantBindingFor(PowerAssistantTarget.NEXO))

        assertEquals(ModuleConfig.GOOGLE_PACKAGE, gemini.packageName)
        assertEquals(ModuleConfig.GOOGLE_ASSISTANT_COMPONENT, gemini.componentName)
        assertEquals(ModuleConfig.NEXO_PACKAGE, nexo.packageName)
        assertEquals(ModuleConfig.NEXO_VOICE_INTERACTION_COMPONENT, nexo.componentName)
    }

    @Test
    fun `automatic configuration requires enabled switch and unchanged target`() {
        assertTrue(
            isAssistantConfigurationCurrent(
                autoConfigEnabled = true,
                expectedTarget = PowerAssistantTarget.GEMINI,
                currentTarget = PowerAssistantTarget.GEMINI,
            ),
        )
        assertFalse(
            isAssistantConfigurationCurrent(
                autoConfigEnabled = false,
                expectedTarget = PowerAssistantTarget.GEMINI,
                currentTarget = PowerAssistantTarget.GEMINI,
            ),
        )
        assertFalse(
            isAssistantConfigurationCurrent(
                autoConfigEnabled = true,
                expectedTarget = PowerAssistantTarget.GEMINI,
                currentTarget = PowerAssistantTarget.NEXO,
            ),
        )
    }

    @Test
    fun `automatic configuration never restores OEM without module ownership`() {
        assertEquals(
            AssistantSelectionAction.CONFIGURE_MANAGED,
            assistantSelectionAction(true, PowerAssistantTarget.GEMINI),
        )
        assertEquals(
            AssistantSelectionAction.CONFIGURE_MANAGED,
            assistantSelectionAction(true, PowerAssistantTarget.NEXO),
        )
        assertEquals(
            AssistantSelectionAction.NONE,
            assistantSelectionAction(false, PowerAssistantTarget.GEMINI),
        )
        assertEquals(
            AssistantSelectionAction.NONE,
            assistantSelectionAction(false, PowerAssistantTarget.OEM),
        )
        assertEquals(AssistantSelectionAction.NONE, assistantSelectionAction(true, PowerAssistantTarget.OEM))
        assertEquals(
            AssistantSelectionAction.NONE,
            assistantSelectionAction(false, PowerAssistantTarget.OEM, hasManagedOwnership = true),
        )
        assertEquals(
            AssistantSelectionAction.RESTORE_OEM,
            assistantSelectionAction(true, PowerAssistantTarget.OEM, hasManagedOwnership = true),
        )
    }

    @Test
    fun `explicit selection configures once even when automatic repair is disabled`() {
        assertEquals(
            AssistantSelectionAction.CONFIGURE_MANAGED,
            assistantSelectionAction(false, PowerAssistantTarget.NEXO, explicitSelection = true),
        )
        assertEquals(
            AssistantSelectionAction.RESTORE_OEM,
            assistantSelectionAction(false, PowerAssistantTarget.OEM, explicitSelection = true),
        )
        assertTrue(isAssistantConfigurationCurrent(false, PowerAssistantTarget.NEXO, PowerAssistantTarget.NEXO, explicitSelection = true))
        assertFalse(isAssistantConfigurationCurrent(false, PowerAssistantTarget.NEXO, PowerAssistantTarget.OEM, explicitSelection = true))
    }

    @Test
    fun `selection requests cannot replay in a different Android user`() {
        assertEquals("0:request", assistantSelectionRequestForUser("0:request", 0))
        assertNull(assistantSelectionRequestForUser("0:request", 10))
        assertEquals("10:request", assistantSelectionRequestForUser("10:request", 10))
        assertNull(assistantSelectionRequestForUser("10:request", 0))
        assertNull(assistantSelectionRequestForUser("10:", 10))
        assertNull(assistantSelectionRequestForUser("", 0))
        assertEquals("legacy-request", assistantSelectionRequestForUser("legacy-request", 0))
        assertNull(assistantSelectionRequestForUser("legacy-request", 10))
    }
}
