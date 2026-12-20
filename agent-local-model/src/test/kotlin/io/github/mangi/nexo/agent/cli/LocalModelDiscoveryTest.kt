package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRecord
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalModelDiscoveryTest {
    @Test fun onlyInstalledTextModelsMatchHintsAndVisionRequirements() {
        val chat = LocalModelRecord("id", "Text", "file", LocalModelFormat.GGUF, 1L, "", serverModelId = "alias")
        val image = chat.copy(id = "image", inputModalities = listOf("text", "image"))
        val models = listOf(
            image.copy(id = "missing"),
            image.copy(id = "vector", outputModalities = listOf("text", "embedding")),
            image.copy(id = "other", format = LocalModelFormat.OTHER),
            chat, image,
        )
        fun find(hint: String?, vision: Boolean) = findLocalChatRecord(models, hint, vision) { it.id != "missing" }
        assertEquals(chat, find("ALIAS", false))
        assertEquals(chat, find("text", false))
        assertEquals(image, find(null, true))
        assertEquals(null, find("id", true))
        assertEquals(null, find("vector", false))
    }
}
