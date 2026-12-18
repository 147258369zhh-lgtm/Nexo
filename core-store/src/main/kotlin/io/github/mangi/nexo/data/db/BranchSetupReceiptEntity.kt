package io.github.mangi.nexo.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index

/** 按 (setup_id, scope) 记录分支初始化回执，scope 取值为 extension 或 project。 */
@Entity(
    tableName = "branch_setup_receipts",
    primaryKeys = ["setup_id", "scope"],
    indices = [Index("conversation_id")],
)
data class BranchSetupReceiptEntity(
    @ColumnInfo(name = "setup_id") val setupId: String,
    @ColumnInfo(name = "scope") val scope: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
) {
    companion object {
        const val SCOPE_EXTENSION: String = "extension"
        const val SCOPE_PROJECT: String = "project"
    }
}
