package io.github.mangi.nexo.agent.approval

import android.content.Context
import org.xmlpull.v1.XmlPullParser
import java.io.File

internal typealias ApprovalPreferenceBackup = io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceBackup
internal typealias ApprovalPreferenceEvidence = io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceEvidence

internal object ApprovalPreferenceBackupTransfer {
    /** Read only negative local evidence without opening SharedPreferences before the full swap. */
    fun localBlockersBeforeFullRestore(context: Context): ApprovalPreferenceBackup {
        val primary = File(context.applicationContext.dataDir, "shared_prefs/nexo_execution_approval_v1.xml")
        val file = File(primary.path + ".bak").takeIf { it.isFile } ?: primary
        val records = if (!file.isFile) emptyList() else readPreferenceRows(file)
            .filter { it.revoked || it.refusals > 0 }
        return ApprovalPreferenceBackup(exportedAt = System.currentTimeMillis(), records = records).also { it.validate() }
    }

    private fun readPreferenceRows(file: File): List<ApprovalPreferenceEvidence> = file.inputStream().buffered().use { input ->
        val parser = android.util.Xml.newPullParser()
        parser.setInput(input, "UTF-8")
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "string" && parser.getAttributeValue(null, "name") == "preferences") {
                val raw = parser.nextText()
                require(raw.length <= 4 * 1024 * 1024) { "审批证据超过恢复限额" }
                val rows = org.json.JSONArray(raw)
                require(rows.length() <= 200)
                return@use (0 until rows.length()).map {
                    ApprovalPreferenceEvidence.fromJson(rows.getJSONObject(it)).also { row -> row.validate() }
                }
            }
        }
        emptyList()
    }
}
