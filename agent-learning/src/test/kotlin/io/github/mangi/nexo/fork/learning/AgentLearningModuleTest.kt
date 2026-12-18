package io.github.mangi.nexo.fork.learning

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLearningModuleTest {
    @Test
    fun learningScopeValidatesGlobalAndScopedKeys() {
        assertTrue(LearningScope.valid("global"))
        assertTrue(LearningScope.valid("project:demo_1"))
        assertFalse(LearningScope.valid("unknown:abc"))
    }
}
