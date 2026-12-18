package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId

enum class NexoBackupFormat(val suffix: String, val title: String) {
    FULL(".nexo-backup", "换机迁移包"),
    JSON(".json", "可选数据 · JSON"),
}

@kotlinx.serialization.Serializable
enum class NexoBackupCompression(val title: String, val detail: String) {
    FAST("快速", "不压缩文件内容，速度更快，适合大目录和定期备份"),
    COMPACT("紧凑", "压缩文本与逻辑快照，文件更小，但大目录可能需要更久"),
}

@kotlinx.serialization.Serializable
enum class NexoBackupContent(val title: String, val detail: String) {
    MODELS("模型配置", "服务商、模型及默认选择"),
    CHATS("会话与角色", "消息、分支、上下文检查点及角色资料"),
    MEMORY("分层记忆", "全局和项目等记忆文档、记忆条目"),
}

/**
 * Backup configuration shared by manual switch-phone exports and scheduled automatic backups.
 * Local LLM weight binaries and Linux rootfs images are always excluded by design; only config
 * manifests travel with [BackupModuleId.MODELS_AND_CREDENTIALS] and [BackupModuleId.APP_SETTINGS].
 */
data class NexoBackupOptions(
    val format: NexoBackupFormat = NexoBackupFormat.FULL,
    val contents: Set<NexoBackupContent> = NexoBackupContent.entries.toSet(),
    val selectedModules: Set<BackupModuleId> = BackupModuleId.ALL,
    val includeAppFiles: Boolean = false,
    val includeNotepad: Boolean = true,
    val compression: NexoBackupCompression = NexoBackupCompression.FAST,
) {
    fun validated(): NexoBackupOptions {
        if (format == NexoBackupFormat.FULL) {
            require(selectedModules.isNotEmpty()) { "请至少选择一个备份模块" }
            return copy(contents = NexoBackupContent.entries.toSet())
        }
        require(contents.isNotEmpty()) { "请至少选择一种备份内容" }
        return this
    }
}
