package io.github.mangi.nexo.agent.memory.kb

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal object KnowledgeBaseTools {
    val NAMES: Set<String> = setOf("knowledge_search", "knowledge_read_section", "knowledge_table_query", "knowledge_table_upsert")

    suspend fun execute(context: Context, toolName: String, args: JSONObject): String = when (toolName) {
        "knowledge_search" -> search(context, args)
        "knowledge_read_section" -> readSection(context, args)
        "knowledge_table_query" -> queryTable(context, args)
        "knowledge_table_upsert" -> upsertTableRow(context, args)
        else -> errorJson("UNKNOWN_TOOL", "未知知识库工具：$toolName")
    }

    suspend fun search(context: Context, args: JSONObject): String {
        val query = args.optString("query").trim()
        if (query.isEmpty()) return errorJson("INVALID_ARGUMENT", "query 不能为空")
        val limit = args.optInt("limit", 6).coerceIn(1, 15)
        val hits = KnowledgeBaseRepository.search(context, query, limit)
        return JSONObject()
            .put("ok", true)
            .put("query", query)
            .put("count", hits.size)
            .put(
                "hits",
                JSONArray().apply {
                    hits.forEach { hit ->
                        put(
                            JSONObject()
                                .put("document_id", hit.documentId)
                                .put("title", hit.documentTitle)
                                .put("chunk_index", hit.chunkIndex)
                                .put("heading", hit.heading)
                                .put("excerpt", hit.excerpt)
                                .put("score", "%.2f".format(hit.score))
                                .put("source_uri", hit.sourceUri),
                        )
                    }
                },
            )
            .toString()
    }

    suspend fun readSection(context: Context, args: JSONObject): String {
        val docId = args.optString("document_id").trim()
        if (docId.isEmpty()) return errorJson("INVALID_ARGUMENT", "document_id 不能为空")
        val startChunk = args.optInt("start_chunk", 0).coerceAtLeast(0)
        val chunkCount = args.optInt("chunk_count", 4).coerceIn(1, 10)
        val result = KnowledgeBaseRepository.readSection(context, docId, startChunk, chunkCount)
            ?: return errorJson("NOT_FOUND", "找不到知识库文档：$docId")
        val (doc, chunks) = result
        return JSONObject()
            .put("ok", true)
            .put("document_id", doc.id)
            .put("title", doc.title)
            .put("total_chunks", doc.chunkCount)
            .put("start_chunk", startChunk)
            .put("source_uri", doc.sourceUri)
            .put(
                "chunks",
                JSONArray().apply {
                    chunks.forEach { c ->
                        put(
                            JSONObject()
                                .put("chunk_index", c.chunkIndex)
                                .put("heading", c.heading)
                                .put("content", c.content),
                        )
                    }
                },
            )
            .toString()
    }

    suspend fun queryTable(context: Context, args: JSONObject): String {
        val tableRef = args.optString("table").trim()
        if (tableRef.isEmpty()) {
            val tables = KnowledgeBaseRepository.observeTables(context)
            // List available tables when table parameter is omitted.
            val all = io.github.mangi.nexo.storage.NexoCoreDatabase.get(context.applicationContext)
                .knowledgeBaseDao().allTables()
            tables.hashCode()
            return JSONObject()
                .put("ok", true)
                .put(
                    "tables",
                    JSONArray().apply {
                        all.forEach { t ->
                            put(
                                JSONObject()
                                    .put("id", t.id)
                                    .put("name", t.name)
                                    .put("description", t.description)
                                    .put("columns", JSONArray(KnowledgeBaseRepository.parseColumns(t))),
                            )
                        }
                    },
                )
                .toString()
        }
        val query = args.optString("query").trim()
        val limit = args.optInt("limit", 25).coerceIn(1, 80)
        val result = KnowledgeBaseRepository.queryTable(context, tableRef, query, limit)
            ?: return errorJson("TABLE_NOT_FOUND", "找不到知识库微表：$tableRef")
        val (table, rows) = result
        return JSONObject()
            .put("ok", true)
            .put("table_id", table.id)
            .put("table_name", table.name)
            .put("columns", JSONArray(KnowledgeBaseRepository.parseColumns(table)))
            .put("count", rows.size)
            .put(
                "rows",
                JSONArray().apply {
                    rows.forEach { row ->
                        put(
                            JSONObject()
                                .put("row_id", row.id)
                                .put("values", JSONObject(KnowledgeBaseRepository.parseRowValues(row)))
                                .put("updated_at", row.updatedAt),
                        )
                    }
                },
            )
            .toString()
    }

    suspend fun upsertTableRow(context: Context, args: JSONObject): String {
        val tableRef = args.optString("table").trim()
        if (tableRef.isEmpty()) return errorJson("INVALID_ARGUMENT", "table 名称或 ID 不能为空")
        val valuesObj = args.optJSONObject("values")
            ?: return errorJson("INVALID_ARGUMENT", "values 对象不能为空")
        val rowId = args.optString("row_id").trim().ifBlank { null }
        val values = linkedMapOf<String, String>()
        val keys = valuesObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.isNotBlank()) values[k] = if (valuesObj.isNull(k)) "" else valuesObj.optString(k)
        }
        if (values.isEmpty()) return errorJson("INVALID_ARGUMENT", "values 至少需要一个字段")
        val dao = io.github.mangi.nexo.storage.NexoCoreDatabase.get(context.applicationContext).knowledgeBaseDao()
        val existing = dao.findTable(tableRef, tableRef)
        if (rowId != null && dao.rowById(rowId)?.let { it.tableId != existing?.id } == true) {
            return errorJson("INVALID_ARGUMENT", "微表行不属于当前表")
        }
        val table = existing ?: KnowledgeBaseRepository.createTable(
            context = context,
            name = tableRef,
            description = args.optString("description").trim(),
            columns = values.keys.toList(),
        )
        val saved = KnowledgeBaseRepository.upsertRow(context, table.id, values, rowId)
        return JSONObject()
            .put("ok", true)
            .put("table_id", table.id)
            .put("table_name", table.name)
            .put("row_id", saved.id)
            .put("created_table", existing == null)
            .toString()
    }

    private fun errorJson(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()
}
