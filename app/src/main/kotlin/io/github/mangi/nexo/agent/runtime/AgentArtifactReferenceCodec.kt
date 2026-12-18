package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference
import io.github.zhh_lgtm.nexo.run.artifacts.RunArtifactReferenceCodec as AgentRunArtifactReferenceCodec
import org.json.JSONArray

/** Compatibility bridge while runtime event and host adapters move behind module boundaries. */
internal object AgentArtifactReferenceCodec {
    fun encode(items: List<RunArtifactReference>): JSONArray = AgentRunArtifactReferenceCodec.encode(items)
    fun decode(raw: String?): List<RunArtifactReference> = AgentRunArtifactReferenceCodec.decode(raw)
    fun decode(items: JSONArray?): List<RunArtifactReference> = AgentRunArtifactReferenceCodec.decode(items)
}
