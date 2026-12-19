package io.github.mangi.nexo.data.repository

import org.junit.Assert.assertEquals
import org.junit.Test

class CharacterMemoryPromptTest {
    @Test fun promptPreservesRecognizedSectionsAndPromotesOnlyThePreamble() {
        val body = "unlayered\n# 项目记忆\nfacts"
        assertEquals("# 核心记忆\nunlayered\n\n# 项目记忆\nfacts", CharacterMemoryRepository.normalizeForInjection(body))
        val alreadyLayered = "# 核心记忆\nknown"
        assertEquals(alreadyLayered, CharacterMemoryRepository.normalizeForInjection(alreadyLayered))
    }
}
