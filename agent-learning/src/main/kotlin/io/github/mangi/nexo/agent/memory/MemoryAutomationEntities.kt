package io.github.mangi.nexo.agent.memory

import androidx.room.Entity
import androidx.room.Index
import androidx.room.ForeignKey
import androidx.room.PrimaryKey
import io.github.zhh_lgtm.nexo.memory.MemoryCategory
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalEntry
import io.github.zhh_lgtm.nexo.memory.MemoryTaxonomy
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import kotlinx.serialization.Serializable

@Serializable
@Entity(
    tableName = "memory_entries",
    indices = [
        Index("scope"),
        Index("status"),
        Index("fingerprint"),
        Index(value = ["scope", "status", "updatedAt"]),
        Index(value = ["status", "updatedAt"]),
    ],
)
data class MemoryEntry(
    @PrimaryKey override val id: String,
    override val scope: String,
    val layer: String,
    override val topic: String,
    override val content: String,
    override val evidence: String,
    override val source: String,
    val fingerprint: String,
    override val status: String = "pending",
    val confidence: Double = 0.7,
    val createdAt: Long,
    override val updatedAt: Long,
    override val expiresAt: Long? = null,
    val conflictIds: String = "",
    val supersedes: String = "",
    val tier: String = "",
    val domain: String = "",
    val importance: Double = 0.5,
    val stability: Double = 0.5,
    val accessCount: Int = 0,
    val lastAccessedAt: Long = 0L,
    val validFrom: Long = 0L,
    val validTo: Long? = null,
    val sourceRef: String = "",
) : MemoryRetrievalEntry {
    fun category() = MemoryCategory.classify(topic, content)
    fun resolvedTier(): MemoryTier = MemoryTaxonomy.resolveTier(scope, layer, tier)
    fun resolvedDomain(): MemoryDomain = MemoryTaxonomy.resolveDomain(scope, layer, domain, topic, content)
    fun effectiveValidFrom(): Long = if (validFrom > 0L) validFrom else createdAt
    fun effectiveSourceRef(): String = sourceRef.ifBlank { source }
}

@Entity(
    tableName = "memory_entities",
    indices = [Index(value = ["canonicalName"], unique = true), Index("scope")],
)
data class MemoryEntityNode(
    @PrimaryKey val id: String,
    val canonicalName: String,
    val displayName: String,
    val kind: String,
    val scope: String,
    val mentionCount: Int = 1,
    val updatedAt: Long,
)

@Entity(
    tableName = "memory_edges",
    indices = [Index("sourceEntityId"), Index("targetEntityId"), Index("entryId"), Index("scope")],
    foreignKeys = [
        ForeignKey(
            entity = MemoryEntry::class,
            parentColumns = ["id"],
            childColumns = ["entryId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class MemoryEntityEdge(
    @PrimaryKey val id: String,
    val sourceEntityId: String,
    val targetEntityId: String,
    val relation: String,
    val weight: Double = 1.0,
    val entryId: String,
    val scope: String,
    val validFrom: Long,
    val validTo: Long? = null,
    val createdAt: Long,
)

@Entity(
    tableName = "memory_embeddings",
    foreignKeys = [
        ForeignKey(
            entity = MemoryEntry::class,
            parentColumns = ["id"],
            childColumns = ["entryId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class MemoryEmbeddingRow(
    @PrimaryKey val entryId: String,
    val modelId: String,
    val dimension: Int,
    val vectorBlob: ByteArray,
    val updatedAt: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MemoryEmbeddingRow) return false
        return entryId == other.entryId &&
            modelId == other.modelId &&
            dimension == other.dimension &&
            updatedAt == other.updatedAt &&
            vectorBlob.contentEquals(other.vectorBlob)
    }

    override fun hashCode(): Int {
        var result = entryId.hashCode()
        result = 31 * result + modelId.hashCode()
        result = 31 * result + dimension
        result = 31 * result + vectorBlob.contentHashCode()
        result = 31 * result + updatedAt.hashCode()
        return result
    }
}

@Entity(
    tableName = "memory_jobs",
    indices = [
        Index("status"),
        Index("createdAt"),
        Index(value = ["status", "createdAt"]),
    ],
)
data class MemoryJob(
    @PrimaryKey val id: String,
    val source: String,
    val scopes: String,
    val text: String,
    val createdAt: Long,
    val status: String = "queued",
    val attempts: Int = 0,
    val updatedAt: Long = createdAt,
    val detail: String = "",
)

/** Derived local index. Only fingerprints/entries, never an extra copy of the raw transcript. */
@Entity(tableName = "memory_search_tokens", primaryKeys = ["token", "entryId"], indices = [Index("entryId")],
    foreignKeys = [ForeignKey(entity = MemoryEntry::class, parentColumns = ["id"], childColumns = ["entryId"], onDelete = ForeignKey.CASCADE)])
data class MemorySearchToken(val token: String, val entryId: String)
