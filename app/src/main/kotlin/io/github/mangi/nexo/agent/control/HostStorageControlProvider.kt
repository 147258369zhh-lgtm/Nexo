package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.agent.terminal.SharedFolderMounts
import io.github.mangi.nexo.data.repository.AutoBackupStore
import org.json.JSONArray
import org.json.JSONObject

internal object HostStorageControlProvider : NexoControlProvider {
    override val providerId = "host_storage"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        registerReadOnly(
            id = "state.backup",
            title = "备份状态",
            category = "系统",
            summary = "读取自动备份时间、格式、内容范围、最近状态与下次条件",
        ) { context ->
            val settings = AutoBackupStore.read(context)
            JSONObject()
                .put("enabled", settings.enabled)
                .put("configured", settings.tree.isNotBlank())
                .put("intervalDays", settings.days)
                .put("hour", settings.hour)
                .put("keepCount", settings.keep)
                .put("chargingOnly", settings.chargingOnly)
                .put("format", settings.options.format.name)
                .put("compression", settings.options.compression.name)
                .put("includeAppFiles", settings.options.includeAppFiles)
                .put("includeNotepad", settings.options.includeNotepad)
                .put("contents", JSONArray(settings.options.contents.map { it.name }))
                .put("lastSuccessAt", AutoBackupStore.lastSuccess(context))
                .put("status", AutoBackupStore.status(context))
        }
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "backup.run_now",
                    title = "立即创建备份",
                    category = "系统",
                    summary = "按已授权的自动备份目录和内容范围排入一次立即备份",
                    danger = NexoControlDanger.WRITE,
                    parameters = JSONObject().put("type", "object").put("properties", JSONObject()),
                    canRead = false,
                ),
                execute = { context, _ ->
                    val settings = AutoBackupStore.read(context)
                    if (settings.tree.isBlank()) {
                        throw NexoControlException("BACKUP_DIRECTORY_REQUIRED", "请先在备份设置中授权保存目录")
                    }
                    io.github.mangi.nexo.data.repository.AutoBackupScheduler.enqueue(context)
                    JSONObject().put("queued", true).put("directoryConfigured", true)
                },
            ),
        )
        registerReadOnly(
            id = "state.shared_folders",
            title = "共享文件夹",
            category = "文件",
            summary = "读取 Android 与 Linux 工作区之间已挂载的文件夹",
        ) { _ ->
            JSONObject().put(
                "folders",
                JSONArray(SharedFolderMounts.current().map { mount ->
                    JSONObject()
                        .put("name", mount.name)
                        .put("sourcePath", mount.sourcePath)
                        .put("linuxPath", "${SharedFolderMounts.LINUX_MOUNTS_ROOT}/${mount.name}")
                }),
            )
        }
    }
}
