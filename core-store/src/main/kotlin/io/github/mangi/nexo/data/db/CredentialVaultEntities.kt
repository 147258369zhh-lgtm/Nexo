package io.github.mangi.nexo.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction

@Entity(
    tableName = "credential_vault_entries",
    indices = [
        Index(value = ["host"]),
        Index(value = ["kind"]),
        Index(value = ["host", "kind"]),
    ],
)
data class CredentialVaultEntity(
    @PrimaryKey val id: String,
    val label: String,
    val kind: String,
    val host: String,
    @ColumnInfo(name = "origin_url") val originUrl: String,
    val username: String,
    @ColumnInfo(name = "encrypted_payload") val encryptedPayload: String,
    @ColumnInfo(name = "cookie_count") val cookieCount: Int,
    val notes: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "last_used_at") val lastUsedAt: Long,
)

@Dao
interface CredentialVaultDao {
    @Query("UPDATE credential_vault_entries SET encrypted_payload = :replacement WHERE id = :id AND encrypted_payload = :previous")
    fun migratePayload(id: String, previous: String, replacement: String): Int

    @Query("SELECT * FROM credential_vault_entries ORDER BY updated_at DESC, created_at DESC")
    fun listAll(): List<CredentialVaultEntity>

    @Query("SELECT * FROM credential_vault_entries WHERE kind = :kind ORDER BY updated_at DESC, created_at DESC")
    fun listByKind(kind: String): List<CredentialVaultEntity>

    @Query("SELECT * FROM credential_vault_entries WHERE host = :host ORDER BY updated_at DESC, created_at DESC")
    fun findByHost(host: String): List<CredentialVaultEntity>

    @Query("SELECT * FROM credential_vault_entries WHERE id = :id LIMIT 1")
    fun findById(id: String): CredentialVaultEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(entry: CredentialVaultEntity)

    /** Encryption runs outside Room. A stale login cannot resurrect or overwrite a newer record. */
    @Transaction
    fun saveIfUnchanged(entry: CredentialVaultEntity, expectedPayload: String?): CredentialVaultEntity {
        val current = findById(entry.id)
        check(current?.encryptedPayload == expectedPayload) { "凭证已变更，请重新确认" }
        val updated = entry.copy(
            createdAt = current?.createdAt ?: entry.createdAt,
            lastUsedAt = current?.lastUsedAt ?: entry.lastUsedAt,
        )
        upsert(updated)
        return updated
    }

    @Query("""
        UPDATE credential_vault_entries SET last_used_at = MAX(last_used_at, :lastUsedAt)
        WHERE id = :id AND host = :host AND encrypted_payload = :payload
    """)
    fun markUsedIfCurrent(id: String, host: String, payload: String, lastUsedAt: Long): Int

    @Query("DELETE FROM credential_vault_entries WHERE id = :id")
    fun deleteById(id: String): Int

    @Query("SELECT COUNT(*) FROM credential_vault_entries")
    fun count(): Int
}
