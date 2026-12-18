package io.github.mangi.nexo.application.backup

import kotlinx.serialization.Serializable

@Serializable
data class LogicalCell(
    val type: Int,
    val longValue: Long? = null,
    val doubleValue: Double? = null,
    val stringValue: String? = null,
    val blobBase64: String? = null,
)

@Serializable
data class LogicalTableSnapshot(
    val database: String,
    val table: String,
    val columns: List<String>,
    val rows: List<List<LogicalCell>>,
)

@Serializable
data class MiniAppLogicalDatabase(
    val safePluginDir: String,
    val ddlStatements: List<String> = emptyList(),
    val tables: List<LogicalTableSnapshot> = emptyList(),
    val sqliteSequence: Map<String, Long> = emptyMap(),
    val userVersion: Int = 0,
)
