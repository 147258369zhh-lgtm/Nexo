package io.github.mangi.nexo.agent.model

import android.os.SharedMemory
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject

/** JSON payloads cross Binder only through SharedMemory; this keeps image data out of Parcel limits. */
object LiteRtHostPayload {
    const val MAX_PAYLOAD_BYTES = 48 * 1024 * 1024
    const val MAX_IMAGES_PER_TURN = 32
    const val MAX_IMAGE_BYTES = 32 * 1024 * 1024
    private const val MAX_TEXT_CHARS = 1_000_000

    fun encode(turns: JSONArray): SharedMemory {
        val bytes = turns.toString().toByteArray(Charsets.UTF_8)
        require(bytes.isNotEmpty() && bytes.size <= MAX_PAYLOAD_BYTES) { "LITERT_IPC_PAYLOAD_LIMIT" }
        val memory = SharedMemory.create("nexo-litert-prompt", bytes.size)
        val target = memory.mapReadWrite()
        try { target.put(bytes) } finally { SharedMemory.unmap(target) }
        memory.setProtect(OsConstants.PROT_READ)
        return memory
    }

    fun decode(memory: SharedMemory): JSONArray = memory.use {
        val source = it.mapReadOnly()
        try {
            require(source.remaining() in 1..MAX_PAYLOAD_BYTES) { "LITERT_IPC_PAYLOAD_LIMIT" }
            val bytes = ByteArray(source.remaining())
            source.get(bytes)
            val turns = JSONArray(bytes.toString(Charsets.UTF_8))
            validate(turns)
            turns
        } finally { SharedMemory.unmap(source) }
    }

    fun validate(turns: JSONArray) {
        require(turns.length() in 0..256) { "LITERT_IPC_TURN_COUNT_INVALID" }
        for (index in 0 until turns.length()) {
            val row = turns.optJSONObject(index) ?: error("LITERT_IPC_TURN_INVALID")
            require(row.optString("role") in setOf("system", "user", "assistant")) { "LITERT_IPC_ROLE_INVALID" }
            require(row.optString("text").length <= MAX_TEXT_CHARS) { "LITERT_IPC_TEXT_LIMIT" }
            val images = row.optJSONArray("images") ?: JSONArray()
            require(images.length() <= MAX_IMAGES_PER_TURN) { "LITERT_IPC_IMAGE_COUNT_LIMIT" }
            for (imageIndex in 0 until images.length()) {
                val image = images.optString(imageIndex)
                require(image.isNotBlank() && image.length <= MAX_PAYLOAD_BYTES) { "LITERT_IPC_IMAGE_REF_INVALID" }
            }
        }
    }

    fun turn(role: String, text: String, images: List<String> = emptyList()): JSONObject = JSONObject()
        .put("role", role).put("text", text).put("images", JSONArray(images))
}



