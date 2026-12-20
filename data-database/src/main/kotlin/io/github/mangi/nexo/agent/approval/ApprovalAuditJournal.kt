package io.github.mangi.nexo.agent.approval

import androidx.room.RoomDatabase
import io.github.mangi.nexo.storage.ApprovalAuditDao
import io.github.mangi.nexo.storage.ApprovalAuditEntity
import io.github.mangi.nexo.storage.ApprovalAuditMigrationEntity
import io.github.mangi.nexo.storage.runOffMain
import org.json.JSONArray
import org.json.JSONObject

class ApprovalAuditJournal<DB : RoomDatabase>(
    private val database: () -> DB,
    private val auditDao: (DB) -> ApprovalAuditDao,
    private val channel: String,
) : ApprovalAuditSink {
    override fun append(value: JSONObject, legacyAudit: String?) {
        val db = database()
        runOffMain(db) {
            val dao = auditDao(db)
            db.runInTransaction {
                val now = System.currentTimeMillis()
                if (legacyAudit != null && dao.markMigrated(ApprovalAuditMigrationEntity(channel)) != -1L) {
                    val previous = JSONArray(legacyAudit)
                    val migratedRows = buildList {
                        for (index in maxOf(0, previous.length() - MAX_ROWS) until previous.length()) {
                            val row = previous.getJSONObject(index)
                            add(ApprovalAuditEntity(channel = channel, payload = row.toString(), createdAt = now))
                        }
                    }
                    if (migratedRows.isNotEmpty()) {
                        dao.insertAll(migratedRows)
                    }
                }
                dao.insert(
                    ApprovalAuditEntity(
                        channel = channel,
                        payload = value.toString(),
                        createdAt = now,
                    ),
                )
                dao.trimChannel(channel, MAX_ROWS)
            }
        }
    }

    fun records(): List<JSONObject> {
        val db = database()
        return runOffMain(db) {
            auditDao(db).payloads(channel).map(::JSONObject)
        }
    }

    override fun discardForRestore() {
        val db = database()
        runOffMain(db) { auditDao(db).discardChannel(channel) }
    }

    private companion object {
        const val MAX_ROWS = 500
    }
}
