package io.github.zhh_lgtm.nexo.run.artifacts

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference
import org.json.JSONArray
import org.json.JSONObject

/** JSON wire adapter stays in the runtime host; the shared artifact DTO lives in kernel-api. */
object RunArtifactReferenceCodec {
    fun encode(items: List<RunArtifactReference>): JSONArray = JSONArray().apply {
        items.distinctBy { it.id }.take(8).forEach { item ->
            put(JSONObject().put("id", item.id).put("name", item.name.take(255)).put("media_type", item.mediaType))
        }
    }

    fun decode(raw: String?): List<RunArtifactReference> = runCatching {
        decode(raw?.let(::JSONArray))
    }.getOrDefault(emptyList())

    fun decode(items: JSONArray?): List<RunArtifactReference> = buildList {
        if (items == null) return@buildList
        for (index in 0 until minOf(items.length(), 8)) {
            val item = items.optJSONObject(index) ?: continue
            val id = item.optString("id").takeIf { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,255}")) } ?: continue
            add(
                RunArtifactReference(
                    id,
                    item.optString("name").take(255).ifBlank { "文件" },
                    item.optString("media_type").takeIf { !item.isNull("media_type") && it.isNotBlank() }?.take(128),
                ),
            )
        }
    }.distinctBy { it.id }
}

