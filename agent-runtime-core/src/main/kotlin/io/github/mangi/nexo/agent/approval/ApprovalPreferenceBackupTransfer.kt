package io.github.mangi.nexo.agent.approval

import android.content.Context
import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceBackup
import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceEvidence

object ApprovalPreferenceBackupTransfer {
    /** Capture negative local evidence before restoring the database. */
    fun localBlockersBeforeFullRestore(context: Context): ApprovalPreferenceBackup {
        val raw = ApprovalPreferenceStorage.open(context.applicationContext).getString("preferences", null)
        val records = if (raw == null) emptyList() else readPreferenceRows(raw)
            .filter { it.revoked || it.refusals > 0 }
        return ApprovalPreferenceBackup(exportedAt = System.currentTimeMillis(), records = records).also { it.validate() }
    }

    private fun readPreferenceRows(raw: String): List<ApprovalPreferenceEvidence> {
        require(raw.length <= 4 * 1024 * 1024) { "审批证据超过恢复限额" }
        val rows = org.json.JSONArray(raw)
        require(rows.length() <= 200)
        return (0 until rows.length()).map {
            ApprovalPreferenceEvidence.fromJson(rows.getJSONObject(it)).also { row -> row.validate() }
        }
    }
}
