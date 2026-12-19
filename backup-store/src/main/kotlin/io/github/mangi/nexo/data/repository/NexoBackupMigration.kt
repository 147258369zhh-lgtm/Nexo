package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.application.backup.SwitchPhoneBackupManifest
import io.github.zhh_lgtm.nexo.application.api.NexoMigrationValidator
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.MigrationArtifactEntry
import io.github.zhh_lgtm.nexo.kernel.api.MigrationCategory
import io.github.zhh_lgtm.nexo.kernel.api.NexoMigrationManifest
import io.github.zhh_lgtm.nexo.kernel.api.NexoProduct

/** Bridges Nexo 2.0 switch-phone backup manifests to the kernel migration contract validator. */
object NexoBackupMigration {
    private val RETIRED_CATEGORIES = mapOf("DSH_HOST" to MigrationCategory.WORKSPACE_FILES)

    fun validateSwitchManifest(manifest: SwitchPhoneBackupManifest): NexoMigrationManifest {
        if (manifest.sourceApplicationId != NexoProduct.APPLICATION_ID) {
            throw NexoBackupException("不支持此备份的来源应用；现有数据未更改。请使用 Nexo 导出的备份。")
        }
        val version = manifest.appVersion.takeIf(String::isNotBlank)
            ?: throw NexoBackupException("迁移包缺少来源版本")
        val contract = try {
            NexoMigrationManifest(
                schemaVersion = manifest.migrationSchemaVersion,
                sourceApplicationId = manifest.sourceApplicationId,
                sourceVersionName = version,
                sourceDatabaseVersions = manifest.databaseVersions,
                createdAt = manifest.exportedAt,
                encrypted = manifest.encrypted,
                entries = manifest.entries.map { entry ->
                    MigrationArtifactEntry(
                        path = entry.path,
                        sha256 = entry.sha256,
                        bytes = entry.size,
                        category = parseCategory(entry.category),
                    )
                },
            )
        } catch (failure: IllegalArgumentException) {
            throw NexoBackupException("迁移清单元数据无效", failure)
        } catch (failure: IllegalStateException) {
            throw NexoBackupException("迁移清单缺少必要元数据", failure)
        }
        val validation = NexoMigrationValidator.validate(contract)
        if (!validation.valid) {
            throw NexoBackupException("迁移校验未通过：${validation.issues.joinToString(", ")}")
        }
        return contract
    }

    fun categoryForModule(module: BackupModuleId, isSecretEntry: Boolean = false, encrypted: Boolean = false): MigrationCategory =
        when {
            isSecretEntry -> if (encrypted) MigrationCategory.CREDENTIALS else MigrationCategory.SETTINGS
            module == BackupModuleId.MODELS_AND_CREDENTIALS -> MigrationCategory.MODELS
            module == BackupModuleId.CONVERSATIONS_AND_BRANCHES -> MigrationCategory.CONVERSATIONS
            module == BackupModuleId.MEMORY_AND_PERSONA -> MigrationCategory.MEMORY
            module == BackupModuleId.NEXO_PLUGINS -> MigrationCategory.WORKSPACE_FILES
            module == BackupModuleId.TASKS_AND_AUTOMATION -> MigrationCategory.TASKS
            module == BackupModuleId.SKILLS_AND_MCP -> MigrationCategory.SKILLS
            module == BackupModuleId.APP_SETTINGS -> MigrationCategory.SETTINGS
            module == BackupModuleId.WORKSPACE_FILES -> MigrationCategory.WORKSPACE_FILES
            else -> MigrationCategory.SETTINGS
        }

    private fun parseCategory(raw: String?): MigrationCategory {
        val name = raw ?: error("MIGRATION_CATEGORY_MISSING")
        return RETIRED_CATEGORIES[name] ?: MigrationCategory.valueOf(name)
    }
}
