package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.Model
import kotlinx.serialization.json.*

internal object KiloFreeCatalog {
    fun parse(body: String): List<Model> {
        val root = Json.parseToJsonElement(body) as? JsonObject ?: error("Kilo 模型目录格式无效")
        val rows = (root["data"] ?: root["models"]) as? JsonArray ?: error("Kilo 模型目录缺少列表")
        val free = rows.filter { (it as? JsonObject)?.get("isFree")?.let { value ->
            (value as? JsonPrimitive)?.let { primitive -> !primitive.isString && primitive.booleanOrNull == true }
        } == true }
        return RemoteModelCatalogParser.parseOpenAiModels(JsonObject(mapOf("data" to JsonArray(free))).toString())
    }
}
