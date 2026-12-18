package io.github.mangi.nexo.agent.context

data class DmpProjection(val name: String, val expression: String, val maxChars: Int = 1024)

data class DmpQuery(
    val resource: String,
    val projection: List<DmpProjection>,
    val selection: String? = null,
    val sortOrder: String? = null,
    val limit: Int = 20,
    val offset: Int = 0,
)

sealed interface DmpQueryResult {
    data class Success(
        val rows: List<Map<String, String?>>,
        val truncatedFields: Set<String> = emptySet(),
    ) : DmpQueryResult

    data class Failure(val code: String, val missingColumn: String? = null) : DmpQueryResult
}

fun interface DmpQueryTransport {
    fun query(query: DmpQuery): DmpQueryResult
}
