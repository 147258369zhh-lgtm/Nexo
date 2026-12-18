package io.github.mangi.nexo.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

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

    @Query("UPDATE credential_vault_entries SET last_used_at = :lastUsedAt WHERE id = :id")
    fun markUsed(id: String, lastUsedAt: Long)

    @Query("DELETE FROM credential_vault_entries WHERE id = :id")
    fun deleteById(id: String): Int

    @Query("SELECT COUNT(*) FROM credential_vault_entries")
    fun count(): Int
}
