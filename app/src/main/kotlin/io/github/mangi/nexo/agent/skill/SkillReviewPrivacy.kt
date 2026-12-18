package io.github.mangi.nexo.agent.skill

import io.github.mangi.nexo.agent.model.ModelConfig
import org.json.JSONObject

internal object SkillReviewPrivacy {
    // Old digests contain clipped text and cannot prove the original run allowed a remote model.
    fun requiresDevice(digest: JSONObject) = digest.opt("on_device_only") != false

    fun shareableRecipe(evidence: List<SkillExperience>): Boolean {
        val sources = evidence.filter { it.state == "accepted" }
        return sources.isNotEmpty() && sources.all {
            runCatching { !requiresDevice(JSONObject(it.digest)) }.getOrDefault(false)
        }
    }

    fun model(restricted: Boolean, preferred: ModelConfig, primary: ModelConfig) =
        if (!restricted || preferred.isEmbeddedLocalTextModel()) preferred else primary.takeIf { it.isEmbeddedLocalTextModel() }
}
