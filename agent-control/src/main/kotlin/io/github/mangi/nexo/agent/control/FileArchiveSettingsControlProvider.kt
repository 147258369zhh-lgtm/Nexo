package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.data.repository.GeneratedFilesArchiveSettingsStore
import org.json.JSONArray
import org.json.JSONObject

object FileArchiveSettingsControlProvider : NexoControlProvider {
    override val providerId = "file_archive"
    const val ID = "settings.files.generated_archive"

    override fun capabilities() = listOf(NexoControlRegistration(
        info = NexoControlCapabilityInfo(
            id = ID,
            title = "生成文件归档",
            category = "文件与文件夹",
            summary = "查询归档目录是否已配置、是否可写，或开关生成文件归档。选择或授权目录必须在文件与文件夹页面由用户完成。",
            danger = NexoControlDanger.WRITE,
            parameters = JSONObject().put("type", "object").put("additionalProperties", false)
                .put("properties", JSONObject().put("enabled", JSONObject().put("type", "boolean")))
                .put("required", JSONArray().put("enabled")),
            canRead = true,
        ),
        read = ::read,
        execute = ::write,
    ))

    private fun read(context: Context): JSONObject {
        val settings = GeneratedFilesArchiveSettingsStore.read(context)
        // Do not disclose the raw SAF URI or document provider account identifiers.
        return JSONObject().put("enabled", settings.enabled).put("configured", settings.configured)
            .put("writable", GeneratedFilesArchiveSettingsStore.hasWriteAccess(context, settings))
    }

    private fun write(context: Context, parameters: JSONObject): JSONObject {
        try {
            GeneratedFilesArchiveSettingsStore.setEnabled(context, parameters.getBoolean("enabled"))
        } catch (failure: IllegalStateException) {
            throw when (failure.message) {
                "GENERATED_FILES_ROOT_REQUIRED" -> NexoControlException("GENERATED_FILES_ROOT_REQUIRED", "请在文件与文件夹里先选择生成文件归档目录")
                "GENERATED_FILES_ROOT_WRITE_PERMISSION_REQUIRED" -> NexoControlException("GENERATED_FILES_ROOT_WRITE_PERMISSION_REQUIRED", "系统未保留目录读写授权，请在文件与文件夹中重新选择目录")
                else -> failure
            }
        }
        return read(context)
    }
}
