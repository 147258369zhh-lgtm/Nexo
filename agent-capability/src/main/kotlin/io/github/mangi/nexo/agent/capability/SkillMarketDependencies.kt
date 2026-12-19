package io.github.mangi.nexo.agent.capability

import android.content.Context
import io.github.mangi.nexo.agent.skill.SkillArchiveInspectionResult
import io.github.mangi.nexo.agent.skill.SkillDependencyAdmission
import io.github.mangi.nexo.agent.skill.SkillDependencyCatalogEntry
import io.github.mangi.nexo.agent.skill.SkillDependencyExpansion
import io.github.mangi.nexo.agent.skill.SkillDependencyInstalledState
import io.github.mangi.nexo.agent.skill.SkillDependencyParser
import io.github.mangi.nexo.agent.skill.SkillDependencyResolver
import io.github.mangi.nexo.agent.skill.SkillDependencySpec
import io.github.mangi.nexo.agent.skill.SkillDependencyTransactionJournal
import io.github.mangi.nexo.agent.skill.SkillIndexEntry
import io.github.mangi.nexo.agent.skill.SkillIndexService
import io.github.mangi.nexo.agent.skill.SkillInstallErrorCode
import io.github.mangi.nexo.agent.skill.SkillInstallResult
import io.github.mangi.nexo.agent.skill.SkillPackageInstaller
import java.io.File
import kotlinx.coroutines.CancellationException

internal class SkillMarketDependencies(
    private val appContext: Context,
    private val index: SkillIndexService,
    private val installer: SkillPackageInstaller,
    private val archives: SkillMarketArchives,
    private val catalog: SkillMarketCatalog,
) {
    /**
     * 先准入再落盘：已安装版本直接复用；缺失依赖只从带校验的来源自动安装；
     * 缺来源、缺校验或无法校验版本时返回待配置；版本/来源冲突在根 Skill 安装前失败关闭。
     */
    suspend fun prepare(
        rootId: String,
        declarations: List<SkillDependencySpec>,
        isCancelled: () -> Boolean,
        failOnSetupRequired: Boolean = false,
        installChild: suspend (SkillMarketItem, SkillDependencyTransactionJournal?, String, Set<String>) -> SkillMarketInstallOutcome,
    ): DependencyPreparation {
        if (rootId.isBlank() || declarations.isEmpty()) return DependencyPreparation()
        if (isCancelled()) return DependencyPreparation(
            failure = "Skill 安装已取消",
            errorCode = SkillInstallErrorCode.CANCELLED,
        )
        val installedEntries = try {
            index.listSkillsForManagement(forceRefresh = true)
        } catch (failure: Exception) {
            failure.rethrowMarketCancellation()
            return DependencyPreparation(
                failure = "无法读取已安装 Skill，依赖尚未安装：" + boundedMessage(failure),
                errorCode = SkillInstallErrorCode.DEPENDENCY_SETUP_REQUIRED,
            )
        }
        val installedById = installedEntries.filter { it.installed }.associateBy { it.id }
        val snapshot = try {
            catalog.search("")
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            failure.rethrowMarketCancellation()
            return DependencyPreparation(
                failure = "无法读取 Skill 来源，依赖尚未安装：" + boundedMessage(failure),
                errorCode = SkillInstallErrorCode.DEPENDENCY_SETUP_REQUIRED,
            )
        }
        val itemsById = snapshot.items.groupBy(SkillMarketItem::skillId)
        val resolver = SkillDependencyResolver<SkillMarketItem>(
            installedById = { id ->
                installedById[id]?.let { entry ->
                    SkillDependencyInstalledState(
                        entry.id,
                        entry.declaration.version ?: entry.provenance?.version,
                        entry.provenance?.sourceId,
                        entry.provenance?.archiveSha256,
                    )
                }
            },
            catalogById = { id ->
                itemsById[id].orEmpty().map { item ->
                    SkillDependencyCatalogEntry(
                        item = item,
                        skillId = item.skillId,
                        version = item.version,
                        sourceId = item.sourceId,
                        sourceName = item.sourceName,
                        trust = item.trust,
                        integrityVerified = item.integrityVerified,
                        archiveSha256 = item.archiveSha256,
                        // Inspect the pinned ZIP even if a catalog supplies an incomplete list of constraints.
                        declarationsAuthoritative = false,
                    )
                }
            },
            expansion = { entry, expectedSha256 ->
                if (isCancelled()) {
                    SkillDependencyExpansion.Unavailable("安装已取消")
                } else {
                    when (val resolved = loadDependencyDeclarations(entry.item, expectedSha256, isCancelled)) {
                        is SkillDependencyExpansion.Declarations -> resolved.copy(
                            declarations = (SkillDependencyParser.parseList(entry.item.dependencies) + resolved.declarations).distinct(),
                        )
                        else -> resolved
                    }
                }
            },
        )
        return when (val admission = resolver.resolve(rootId, declarations)) {
            is SkillDependencyAdmission.Conflict -> DependencyPreparation(
                failure = "Skill 依赖冲突，已停止安装：" + admission.issues.joinToString("；") { issue ->
                    issue.dependencyId + " " + issue.message
                },
                errorCode = SkillInstallErrorCode.DEPENDENCY_SETUP_REQUIRED,
            )
            is SkillDependencyAdmission.SetupRequired -> {
                val issues = admission.issues.map { issue -> issue.message }.distinct()
                if (failOnSetupRequired) {
                    DependencyPreparation(
                        failure = "本地 ZIP 的 Skill 依赖尚未满足，根 Skill 未安装：" + issues.joinToString("；"),
                        errorCode = SkillInstallErrorCode.DEPENDENCY_SETUP_REQUIRED,
                    )
                } else {
                    DependencyPreparation(warnings = issues)
                }
            }
            is SkillDependencyAdmission.Ready -> {
                val warnings = mutableListOf<String>()
                val transaction = try {
                    beginDependencyTransaction(rootId, admission, installedById)
                } catch (failure: Exception) {
                    failure.rethrowMarketCancellation()
                    return DependencyPreparation(
                        failure = "Skill 依赖记录无法读取，已停止安装",
                        errorCode = SkillInstallErrorCode.IO_ERROR,
                    )
                }
                try {
                    admission.installOrder.forEach { entry ->
                        if (isCancelled()) {
                            transaction.abandon()
                            return DependencyPreparation(failure = "Skill 安装已取消", errorCode = SkillInstallErrorCode.CANCELLED)
                        }
                        val expectedDigest = admission.expectedArchiveSha256[entry.skillId]
                        if (expectedDigest != null && entry.item.archiveSha256 != null &&
                            !expectedDigest.equals(entry.item.archiveSha256, ignoreCase = true)
                        ) {
                            transaction.abandon()
                            return DependencyPreparation(failure = "Skill 依赖 " + entry.skillId + " 的 catalog 摘要与声明不一致",
                                errorCode = SkillInstallErrorCode.DEPENDENCY_SETUP_REQUIRED)
                        }
                        when (
                            val outcome = installChild(
                                entry.item.copy(archiveSha256 = expectedDigest ?: entry.item.archiveSha256),
                                transaction.transaction,
                                entry.skillId,
                                admission.owners[entry.skillId].orEmpty(),
                            )
                        ) {
                            is SkillMarketInstallOutcome.Success -> {
                                if (outcome.setupRequiredSkillIds.isNotEmpty()) {
                                    warnings += "依赖 " + entry.skillId + " 仍需配置：" +
                                        outcome.prerequisiteWarnings.joinToString("；")
                                }
                            }
                            is SkillMarketInstallOutcome.Conflict -> {
                                // The concurrent install was not part of the version and digest admission above.
                                transaction.abandon()
                                return DependencyPreparation(
                                    failure = "Skill 依赖 " + entry.skillId + " 安装冲突，已停止安装",
                                    errorCode = SkillInstallErrorCode.DEPENDENCY_SETUP_REQUIRED,
                                )
                            }
                            is SkillMarketInstallOutcome.ConfirmationRequired -> {
                                transaction.abandon()
                                return DependencyPreparation(
                                    failure = "Skill 依赖 " + entry.skillId + " 缺少可校验来源",
                                    errorCode = SkillInstallErrorCode.DEPENDENCY_SETUP_REQUIRED,
                                )
                            }
                            is SkillMarketInstallOutcome.Failure -> {
                                transaction.abandon()
                                return DependencyPreparation(
                                    failure = "Skill 依赖 " + entry.skillId + " 安装失败：" + outcome.message,
                                    errorCode = SkillInstallErrorCode.DEPENDENCY_SETUP_REQUIRED,
                                )
                            }
                        }
                    }
                    DependencyPreparation(
                        rootEdges = admission.edges[rootId].orEmpty(),
                        transaction = transaction,
                        warnings = warnings,
                    )
                } catch (failure: Throwable) {
                    transaction.abandon()
                    throw failure
                }
            }
        }
    }

    private fun beginDependencyTransaction(
        rootId: String,
        admission: SkillDependencyAdmission.Ready<SkillMarketItem>,
        initial: Map<String, SkillIndexEntry>,
    ): DependencyTransactionHandle =
        index.withMutationLock {
            val current = index.listSkillsForManagement(forceRefresh = true).filter { it.installed }.associateBy { it.id }
            val newIds = admission.newInstalledIds
            check(newIds.none(current::containsKey) && admission.reusedIds.all { current[it] == initial[it] })
            val planned = index.captureRegistryRecoverySnapshots(newIds.toList()).map { snapshot ->
                check(!snapshot.entryExisted)
                SkillDependencyTransactionJournal.InstalledDependency(snapshot.skillId, snapshot)
            }
            val transaction = SkillDependencyTransactionJournal.begin(
                skillsRoot = File(appContext.filesDir, "skills"),
                ownerSnapshots = index.captureInstalledSkillDependencyOwners(listOf(rootId) + newIds),
                installedDependencies = planned,
                rootId = rootId,
            )
            try {
                transaction.holdForInstall()
            } catch (failure: Throwable) {
                transaction.clear()
                throw failure
            }
            DependencyTransactionHandle(transaction, index)
        }

    /** 读取下一层声明前，重新下载并检查选中 catalog 条目的同一归档。 */
    private fun loadDependencyDeclarations(
        item: SkillMarketItem,
        expectedSha256: String?,
        isCancelled: () -> Boolean,
    ): SkillDependencyExpansion {
        return try {
            when (item.sourceType) {
                SkillSourceType.GITHUB_REPOSITORY, SkillSourceType.GITLAB_REPOSITORY, SkillSourceType.GITEE_REPOSITORY ->
                    archives.withRepositoryArchive(item) { archive, _ ->
                        extractDependencyDeclarations(archive, item.skillId, item.path, expectedSha256, isCancelled)
                    }
                SkillSourceType.HTTP_CATALOG -> {
                    val download = archives.downloadHttpArchive(item, isCancelled)
                    try {
                        extractDependencyDeclarations(
                            download.file,
                            item.skillId,
                            null,
                            expectedSha256 ?: item.archiveSha256,
                            isCancelled,
                            localArchive = true,
                            requireExpectedSha256 = true,
                        )
                    } finally {
                        download.file.delete()
                    }
                }
                else -> SkillDependencyExpansion.Unavailable("不支持的来源类型")
            }
        } catch (failure: SkillCatalogException) {
            if (failure.code == "CHECKSUM_MISMATCH") SkillDependencyExpansion.ChecksumMismatch(boundedMessage(failure))
            else SkillDependencyExpansion.Unavailable(boundedMessage(failure))
        } catch (failure: Throwable) {
            failure.rethrowMarketCancellation()
            SkillDependencyExpansion.Unavailable(boundedMessage(failure))
        }
    }

    private fun extractDependencyDeclarations(
        archive: File,
        expectedId: String,
        path: String?,
        expectedSha256: String?,
        isCancelled: () -> Boolean,
        localArchive: Boolean = false,
        requireExpectedSha256: Boolean = false,
    ): SkillDependencyExpansion {
        if (requireExpectedSha256 && expectedSha256 == null) {
            return SkillDependencyExpansion.Unavailable("未提供归档摘要，不能读取下一层依赖")
        }
        if (isCancelled()) return SkillDependencyExpansion.Unavailable("安装已取消")
        val inspection = if (localArchive) {
            installer.inspectLocalZip({ archive.inputStream() }, isCancelled)
        } else {
            installer.inspectRepositoryZip({ archive.inputStream() }, isCancelled)
        }
        if (inspection !is SkillArchiveInspectionResult.Success) {
            return SkillDependencyExpansion.Unavailable("归档 Skill 结构无效")
        }
        val actual = inspection.archiveSha256 ?: return SkillDependencyExpansion.Unavailable("归档摘要不可用")
        if (expectedSha256 != null && !actual.equals(expectedSha256, ignoreCase = true)) {
            return SkillDependencyExpansion.ChecksumMismatch("声明摘要与实际归档不一致")
        }
        val normalizedPath = path?.trim()?.removeSuffix("/")
        val candidate = inspection.candidates.firstOrNull {
            normalizedPath == null || it.relativePath == normalizedPath
        }
            ?: return SkillDependencyExpansion.Unavailable("归档中未找到对应 Skill")
        if (candidate.id != expectedId) return SkillDependencyExpansion.ChecksumMismatch("Skill 归档与目录不匹配")
        return SkillDependencyExpansion.Declarations(candidate.skillDependencies, actual)
    }

}

internal data class DependencyPreparation(
    val rootEdges: Set<String> = emptySet(),
    val transaction: DependencyTransactionHandle? = null,
    val warnings: List<String> = emptyList(),
    val failure: String? = null,
    val errorCode: SkillInstallErrorCode? = null,
)

internal class DependencyTransactionHandle(
    val transaction: SkillDependencyTransactionJournal?,
    private val index: SkillIndexService,
) {
    private var settled = false

    fun finish(result: SkillInstallResult, outcome: SkillMarketInstallOutcome? = null) {
        if (settled) return
        if (result is SkillInstallResult.Success && (outcome == null || outcome is SkillMarketInstallOutcome.Success)) {
            transaction?.let { journal ->
                try {
                    index.withMutationLock(setOf(journal.operationDirectory)) {
                        journal.releaseForRecovery()
                        journal.complete()
                    }
                } finally {
                    journal.releaseForRecovery()
                }
            }
            settled = true
        } else {
            abandon()
        }
    }

    fun abandon() {
        if (settled || transaction == null) return
        // The index lock runs journal recovery and restores registry records under the process/file lock.
        transaction.releaseForRecovery()
        index.withMutationLock { Unit }
        settled = true
    }
}
