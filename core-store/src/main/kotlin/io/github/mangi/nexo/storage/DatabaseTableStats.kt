package io.github.mangi.nexo.storage

data class DatabaseTableStats(
    val databaseName: String,
    val fileBytes: Long,
    val tableRowCounts: Map<String, Long>,
) {
    val totalRows: Long
        get() = tableRowCounts.values.sum()

    fun rowCount(tableName: String): Long = tableRowCounts[tableName] ?: 0L
}
