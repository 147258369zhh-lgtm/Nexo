package io.github.mangi.nexo.agent.skill

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.ReasoningEffort
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SkillReviewPrivacyTest {
    private val remote = ModelConfig(baseUrl = "https://example.invalid", apiKey = "", model = "test",
        systemPrompt = "", reasoningEffort = ReasoningEffort.OFF)

    @Test fun privateOrUnknownProvenanceCannotEnterAnotherCloudReview() {
        fun evidence(marker: Boolean?) = SkillExperience("run", "owner-workflow",
            JSONObject().apply { marker?.let { put("on_device_only", it) } }.toString(), "", 1, state = "accepted")
        val ordinary = evidence(false)
        assertTrue(SkillReviewPrivacy.shareableRecipe(listOf(ordinary)))
        for (other in listOf(evidence(true), evidence(null), ordinary.copy(digest = "bad json"))) {
            assertFalse(SkillReviewPrivacy.shareableRecipe(listOf(ordinary, other)))
        }
        assertFalse(SkillReviewPrivacy.shareableRecipe(listOf(ordinary.copy(state = "used_success"))))
        assertFalse(SkillReviewPrivacy.shareableRecipe(emptyList()))
    }

    @Test fun privateSourceCanUseEmbeddedRoleOrPrimaryAndNeverACloudOrLoopbackEndpoint() {
        val local = remote.copy(providerId = "nexo-local-model-runtime-gguf")
        val loopback = remote.copy(baseUrl = "http://127.0.0.1:8080")
        assertNull(SkillReviewPrivacy.model(true, remote, loopback))
        assertEquals(local, SkillReviewPrivacy.model(true, remote, local))
        assertEquals(local, SkillReviewPrivacy.model(true, local, remote))
        assertEquals(remote, SkillReviewPrivacy.model(false, remote, local))
    }
}
