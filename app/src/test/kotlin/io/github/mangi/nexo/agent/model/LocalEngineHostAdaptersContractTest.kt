package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalEngineHostAdaptersContractTest {

    @Test
    fun allFourEngineKindsMapProcessesProvidersClientsAndSlotsDeterministically() {
        val descriptors = NexoLocalEngines.hostDescriptors()
        assertEquals(4, descriptors.size)

        val litert = descriptors.getValue(LocalEngineKind.LITERT_TEXT)
        assertEquals(":litert", litert.processName)
        assertEquals(LocalEngineSlotClass.TEXT_LLM, litert.slotClass)
        assertEquals(LocalModelRepository.BUILTIN_PROVIDER_ID, litert.providerId)
        assertEquals("litert_lm_builtin", litert.clientId)

        val gguf = descriptors.getValue(LocalEngineKind.GGUF_TEXT)
        assertEquals(":gguf", gguf.processName)
        assertEquals(LocalEngineSlotClass.TEXT_LLM, gguf.slotClass)
        assertEquals(LocalModelRepository.BUILTIN_GGUF_PROVIDER_ID, gguf.providerId)
        assertEquals("llama_cpp_gguf_builtin", gguf.clientId)

        val mnn = descriptors.getValue(LocalEngineKind.MNN_TEXT)
        assertEquals(":mnn", mnn.processName)
        assertEquals(LocalEngineSlotClass.TEXT_LLM, mnn.slotClass)
        assertEquals(LocalModelRepository.BUILTIN_MNN_PROVIDER_ID, mnn.providerId)
        assertEquals("mnn_builtin", mnn.clientId)

        val embedding = descriptors.getValue(LocalEngineKind.EMBEDDING)
        assertEquals(":embedding", embedding.processName)
        assertEquals(LocalEngineSlotClass.EMBEDDING, embedding.slotClass)
        assertNull(embedding.providerId)
        assertNull(embedding.clientId)

        // Reverse lookups match both built-in provider IDs and internal client IDs.
        assertEquals(LocalEngineKind.LITERT_TEXT, LocalEngineKind.fromProviderId(LocalModelRepository.BUILTIN_PROVIDER_ID))
        assertEquals(LocalEngineKind.LITERT_TEXT, LocalEngineKind.fromProviderId("litert_lm_builtin"))
        assertEquals(LocalEngineKind.GGUF_TEXT, LocalEngineKind.fromProviderId(LocalModelRepository.BUILTIN_GGUF_PROVIDER_ID))
        assertEquals(LocalEngineKind.GGUF_TEXT, LocalEngineKind.fromProviderId("llama_cpp_gguf_builtin"))
        assertEquals(LocalEngineKind.MNN_TEXT, LocalEngineKind.fromProviderId(LocalModelRepository.BUILTIN_MNN_PROVIDER_ID))
        assertEquals(LocalEngineKind.MNN_TEXT, LocalEngineKind.fromProviderId("mnn_builtin"))
        assertNull(LocalEngineKind.fromProviderId("openai"))

        assertEquals(LocalEngineKind.LITERT_TEXT, LocalEngineKind.fromFormat(LocalModelFormat.LITERT_LM, isEmbedding = false))
        assertEquals(LocalEngineKind.EMBEDDING, LocalEngineKind.fromFormat(LocalModelFormat.LITERT_LM, isEmbedding = true))
        assertEquals(LocalEngineKind.GGUF_TEXT, LocalEngineKind.fromFormat(LocalModelFormat.GGUF))
        assertEquals(LocalEngineKind.MNN_TEXT, LocalEngineKind.fromFormat(LocalModelFormat.MNN))
        assertNull(LocalEngineKind.fromFormat(LocalModelFormat.ONNX))
    }
}
