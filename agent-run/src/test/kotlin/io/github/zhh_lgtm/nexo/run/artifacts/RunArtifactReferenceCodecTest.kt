package io.github.zhh_lgtm.nexo.run.artifacts

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RunArtifactReferenceCodecTest {
    @Test
    fun encodingDeduplicatesAndBoundsRowsAndFieldLengths() {
        val items = (0..8).map { index ->
            RunArtifactReference("artifact-$index", "n".repeat(300), "m".repeat(140))
        } + RunArtifactReference("artifact-0", "duplicate")

        val encoded = RunArtifactReferenceCodec.encode(items)

        assertEquals(8, encoded.length())
        assertEquals("artifact-0", encoded.getJSONObject(0).getString("id"))
        assertEquals(255, encoded.getJSONObject(0).getString("name").length)
        assertEquals(140, encoded.getJSONObject(0).getString("media_type").length)
    }

    @Test
    fun decodingSkipsInvalidRowsDeduplicatesAndUsesTheExistingDefaultName() {
        val payload = JSONArray()
            .put(JSONObject().put("id", "artifact:valid").put("name", " ").put("media_type", "image/png"))
            .put(JSONObject().put("id", "artifact:valid").put("name", "duplicate"))
            .put(JSONObject().put("id", "../private").put("name", "unsafe"))
            .put(JSONObject().put("id", "bad id").put("name", "unsafe"))
            .put(JSONObject().put("id", "artifact-second").put("media_type", JSONObject.NULL))

        val decoded = RunArtifactReferenceCodec.decode(payload)

        assertEquals(
            listOf(
                RunArtifactReference("artifact:valid", "文件", "image/png"),
                RunArtifactReference("artifact-second", "文件", null),
            ),
            decoded,
        )
        assertTrue(RunArtifactReferenceCodec.decode("not-json").isEmpty())
        assertTrue(RunArtifactReferenceCodec.decode(null as String?).isEmpty())
    }

    @Test
    fun decodingReadsAtMostEightRowsAndBoundsUntrustedStrings() {
        val payload = JSONArray().apply {
            repeat(9) {
                put(JSONObject().put("id", "id-$it").put("name", "N".repeat(300)).put("media_type", "m".repeat(140)))
            }
        }

        val decoded = RunArtifactReferenceCodec.decode(payload)

        assertEquals(8, decoded.size)
        assertTrue(decoded.all { it.name.length == 255 })
        assertTrue(decoded.all { it.mediaType?.length == 128 })
    }
}
