package io.github.mangi.nexo.agent.skill

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltinSkillAssetStoreTest {
    @Test
    fun previousBundledButlerIsRecognizedWithoutOverwritingCustomizations() {
        val previous = requireNotNull(javaClass.getResource("/software-butler-previous.md")).readText()
        assertTrue(isPriorBundledButler(previous))
        assertTrue(isPriorBundledButler(previous.replace("\n", "\r\n")))
        assertFalse(isPriorBundledButler(previous + "\nUser customization"))
    }
}
