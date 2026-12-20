package io.github.mangi.nexo.agent.plugin2

import org.json.JSONArray
import org.json.JSONObject

internal fun plugin2InventoryJson(store: Plugin2Store): String {
    val records = store.listRecords()
    val safeMode = store.isSafeMode()
    return plugin2Inventory(store, records, safeMode, includePrimaryPage = false).toString(2)
}

internal fun plugin2Inventory(
    store: Plugin2Store,
    records: List<Plugin2Record>,
    safeMode: Boolean,
    includePrimaryPage: Boolean,
): JSONObject {
    val arr = JSONArray()
    records.forEach { arr.put(plugin2RecordSummary(it, safeMode, includePrimaryPage)) }
    return JSONObject()
        .put("ok", true)
        .put("safe_mode", safeMode)
        .put("dev_root", store.devRoot.absolutePath)
        .put("plugins", arr)
        .put("dev_directories", JSONArray(store.listDevDirectories().map { it.absolutePath }))
}

internal fun plugin2RecordSummary(record: Plugin2Record, safeMode: Boolean, includePrimaryPage: Boolean): JSONObject = JSONObject()
    .put("id", record.id)
    .put("app_type", record.manifest.appType)
    .put("name", record.manifest.name.resolve())
    .put("version", record.version)
    .withInstallationStatus(record, safeMode)
    .apply { if (includePrimaryPage) put("primary_page", record.manifest.primaryEntryPage() ?: JSONObject.NULL) }
    .put("tripped_reason", record.trippedReason ?: JSONObject.NULL)
    .put("source_path", record.sourcePath)
    .put("tools", record.manifest.contributes.tools.size)
    .put("ui_entries", record.manifest.contributes.uiEntries.size)
    .put("screens", record.manifest.contributes.screens.size)

fun JSONObject.withInstallationStatus(record: Plugin2Record, safeMode: Boolean): JSONObject =
    put("enabled", record.enabled).put("approved", record.approved).put("operational", record.isOperational(safeMode))
        .put("trust_tier", record.trustTier.wireValue)
        .put("status", when {
            record.isOperational(safeMode) -> "installed_operational"
            !record.approved -> "installed_pending_approval"
            !record.enabled -> "installed_disabled"
            safeMode -> "installed_safe_mode"
            else -> "installed_tripped"
        })
