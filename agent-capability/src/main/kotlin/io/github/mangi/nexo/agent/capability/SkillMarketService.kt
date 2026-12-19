package io.github.mangi.nexo.agent.capability

import android.content.Context
import io.github.mangi.nexo.agent.skill.SkillArchiveInspectionResult
import io.github.mangi.nexo.agent.skill.SkillArchiveQuotaReason
import io.github.mangi.nexo.agent.skill.SkillDependencyParser
import io.github.mangi.nexo.agent.skill.SkillDependencySpec
import io.github.mangi.nexo.agent.skill.SkillDependencyTransactionJournal
import io.github.mangi.nexo.agent.skill.SkillIndexService
import io.github.mangi.nexo.agent.skill.SkillInstallError
import io.github.mangi.nexo.agent.skill.SkillInstallErrorCode
import io.github.mangi.nexo.agent.skill.SkillInstallResult
import io.github.mangi.nexo.agent.skill.SkillPackageInstaller
import io.github.mangi.nexo.agent.skill.SkillProvenance
import io.github.mangi.nexo.agent.skill.SkillProvenanceStore
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.io.Closeable
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

class SkillMarketService(
    context: Context,
    baseClient: OkHttpClient,
    private val index: SkillIndexService,
    private val installer: SkillPackageInstaller,
    private val provenanceStore: SkillProvenanceStore,
    private val backupCurrent: (String) -> Unit,
    private val captureMissingRequirements: () -> (List<String>) -> List<String>,
    private val dependencyInstallObserver: (String?) -> Unit = {},
) : Closeable {
    private val appContext = context.applicationContext
    private val sourceStore = SkillSourceStore(appContext)
    private val archives = SkillMarketArchives(appContext, baseClient)
    private val catalog = SkillMarketCatalog(sourceStore, archives)
    private val dependencies = SkillMarketDependencies(appContext, index, installer, archives, catalog)

    fun sources(): List<SkillSourceDefinition> = sourceStore.load()

    fun saveSources(sources: List<SkillSourceDefinition>): List<SkillSourceDefinition> =
        sourceStore.save(sources)

    fun addSource(
        type: String,
        name: String,
        location: String,
        ref: String? = null,
        path: String? = null,
    ): List<SkillSourceDefinition> = sourceStore.add(type, name, location, ref, path)

    fun setSourceEnabled(sourceId: String, enabled: Boolean): List<SkillSourceDefinition> =
        sourceStore.setEnabled(sourceId, enabled)

    fun deleteSource(sourceId: String): List<SkillSourceDefinition> =
        sourceStore.delete(sourceId)

    fun resetBuiltinSources(): List<SkillSourceDefinition> = sourceStore.resetBuiltinSources()

    suspend fun search(query: String = ""): SkillMarketSnapshot = catalog.search(query)

    suspend fun loadDetails(item: SkillMarketItem): SkillMarketDetails = catalog.loadDetails(item)

    override fun close() = archives.close()

    /**
     * GitHub 安装固定到搜索结果中的 commit；HTTPS 目录只有校验和匹配才自动安装。
     * 无校验和目录必须经过 allowUnverified=true 的显式确认。
     */
    suspend fun install(
        item: SkillMarketItem,
        replaceSkillId: String? = null,
        allowUnverified: Boolean = false,
        isCancelled: () -> Boolean = { false },
        resolveDependencies: Boolean = true,
    ): SkillMarketInstallOutcome = withContext(Dispatchers.IO) {
        val caller = currentCoroutineContext()
        installBySource(item, replaceSkillId, allowUnverified, { !caller.isActive || isCancelled() }, resolveDependencies)
    }

    private suspend fun installBySource(
        item: SkillMarketItem,
        replaceSkillId: String?,
        allowUnverified: Boolean,
        isCancelled: () -> Boolean,
        resolveDependencies: Boolean,
        parentTransaction: SkillDependencyTransactionJournal? = null,
        dependencySkillId: String? = null,
        admittedEdges: Set<String> = emptySet(),
    ): SkillMarketInstallOutcome {
        currentCoroutineContext().ensureActive()
        if (dependencySkillId != null) dependencyInstallObserver(dependencySkillId)
        if (!item.integrityVerified && !allowUnverified) {
            return SkillMarketInstallOutcome.ConfirmationRequired(
                reason = "该来源没有提供 SHA-256 校验和，安装前需要确认信任来源",
            )
        }
        if (replaceSkillId != null) {
            runCatching { backupCurrent(replaceSkillId) }
                .onFailure { failure ->
                    failure.rethrowMarketCancellation()
                    return SkillMarketInstallOutcome.Failure(
                        "更新前无法创建版本备份：" + boundedMessage(failure),
                    )
                }
        }
        return try {
            when (item.sourceType) {
                SkillSourceType.GITHUB_REPOSITORY, SkillSourceType.GITLAB_REPOSITORY, SkillSourceType.GITEE_REPOSITORY ->
                    installRepository(item, replaceSkillId, isCancelled, resolveDependencies, parentTransaction, dependencySkillId, admittedEdges)
                SkillSourceType.HTTP_CATALOG ->
                    installHttp(item, replaceSkillId, isCancelled, resolveDependencies, parentTransaction, dependencySkillId, admittedEdges)
                else -> SkillMarketInstallOutcome.Failure("不支持的 Skill 来源类型")
            }
        } catch (failure: Throwable) {
            failure.rethrowMarketCancellation()
            SkillMarketInstallOutcome.Failure(boundedMessage(failure))
        }
    }


    private suspend fun prepareDependencies(
        rootId: String,
        declarations: List<SkillDependencySpec>,
        isCancelled: () -> Boolean,
        failOnSetupRequired: Boolean = false,
    ): DependencyPreparation = dependencies.prepare(rootId, declarations, isCancelled, failOnSetupRequired) { item, journal, id, edges ->
        installBySource(
            item = item, replaceSkillId = null, allowUnverified = false, isCancelled = isCancelled,
            resolveDependencies = false, parentTransaction = journal, dependencySkillId = id, admittedEdges = edges,
        )
    }

    /** Local ZIP dependencies are admitted from the configured market before the ZIP itself is installed. */
    suspend fun installLocalZip(
        openStream: () -> InputStream,
        replaceUserSkill: Boolean,
        expectedReplacementId: String?,
        expectedArchiveSha256: String?,
        isCancelled: () -> Boolean = { false },
    ): SkillInstallResult = withContext(Dispatchers.IO) {
        val caller = currentCoroutineContext()
        val cancelled = { !caller.isActive || isCancelled() }
        val staged = try {
            archives.materializeLocalArchive(openStream, cancelled)
        } catch (failure: Throwable) {
            failure.rethrowMarketCancellation()
            return@withContext SkillInstallResult.Failure(
                SkillInstallError(
                    code = when ((failure as? SkillCatalogException)?.code) {
                        "INSTALL_CANCELLED" -> SkillInstallErrorCode.CANCELLED
                        SkillArchiveQuotaReason.ARCHIVE_TOO_LARGE.name -> SkillInstallErrorCode.ARCHIVE_TOO_LARGE
                        else -> SkillInstallErrorCode.IO_ERROR
                    },
                    message = boundedMessage(failure),
                ),
            )
        }
        try {
            // Keep the original, hashed private staging file through dependency admission.
            val inspection = installer.inspectLocalZip({ staged.file.inputStream() }, cancelled)
            if (inspection is SkillArchiveInspectionResult.Failure) {
                return@withContext SkillInstallResult.Failure(inspection.error)
            }
            inspection as SkillArchiveInspectionResult.Success
            val candidate = inspection.candidates.single()
            val archiveSha256 = staged.sha256
            if (inspection.archiveSha256 != archiveSha256) {
                return@withContext SkillInstallResult.Failure(
                    SkillInstallError(SkillInstallErrorCode.CHECKSUM_MISMATCH, "本地 Skill ZIP 摘要不一致"),
                )
            }

            if (replaceUserSkill) {
                val expectedId = expectedReplacementId?.trim().orEmpty()
                val expectedDigest = expectedArchiveSha256?.trim().orEmpty()
                if (expectedId.isBlank() || candidate.id != expectedId || !LOCAL_SHA256.matches(expectedDigest)) {
                    return@withContext SkillInstallResult.Failure(
                        SkillInstallError(
                            SkillInstallErrorCode.INVALID_SELECTION,
                            "替换确认与本地 Skill ZIP 不匹配",
                        ),
                    )
                }
                if (archiveSha256 != expectedDigest) {
                    return@withContext SkillInstallResult.Failure(
                        SkillInstallError(
                            SkillInstallErrorCode.CHECKSUM_MISMATCH,
                            "本地 Skill ZIP 内容与已确认归档不一致",
                        ),
                    )
                }
            } else {
                if (expectedReplacementId != null) {
                    return@withContext SkillInstallResult.Failure(
                        SkillInstallError(
                            SkillInstallErrorCode.INVALID_SELECTION,
                            "仅替换用户 Skill 时可指定替换身份",
                        ),
                    )
                }
                if (expectedArchiveSha256 != null) {
                    if (!LOCAL_SHA256.matches(expectedArchiveSha256)) {
                        return@withContext SkillInstallResult.Failure(
                            SkillInstallError(
                                SkillInstallErrorCode.INVALID_SELECTION,
                                "Skill 归档摘要必须是小写 SHA-256",
                            ),
                        )
                    }
                    if (archiveSha256 != expectedArchiveSha256) {
                        return@withContext SkillInstallResult.Failure(
                            SkillInstallError(
                                SkillInstallErrorCode.CHECKSUM_MISMATCH,
                                "本地 Skill ZIP SHA-256 与确认摘要不一致",
                            ),
                        )
                    }
                }
            }

            installer.inspectLocalZipConflict(candidate, archiveSha256, replaceUserSkill)?.let {
                return@withContext it
            }
            val preparation = prepareDependencies(
                rootId = candidate.id,
                declarations = candidate.skillDependencies,
                isCancelled = cancelled,
                failOnSetupRequired = true,
            )
            preparation.failure?.let { message ->
                return@withContext SkillInstallResult.Failure(
                    SkillInstallError(
                        code = preparation.errorCode ?: SkillInstallErrorCode.DEPENDENCY_SETUP_REQUIRED,
                        message = message,
                    ),
                )
            }
            val transaction = preparation.transaction ?: DependencyTransactionHandle(null, index)
            val result = try {
                if (cancelled()) {
                    transaction.abandon()
                    return@withContext SkillInstallResult.Failure(
                        SkillInstallError(SkillInstallErrorCode.CANCELLED, "Skill 安装已取消"),
                    )
                }
                if (replaceUserSkill && !expectedReplacementId.isNullOrBlank()) {
                    runCatching {
                        index.withMutationLock(transaction.transaction?.operationDirectory?.let(::setOf).orEmpty()) {
                            backupCurrent(expectedReplacementId)
                        }
                    }
                        .onFailure { failure ->
                            transaction.abandon()
                            failure.rethrowMarketCancellation()
                            return@withContext SkillInstallResult.Failure(
                                SkillInstallError(
                                    SkillInstallErrorCode.IO_ERROR,
                                    "更新前无法创建版本备份：" + boundedMessage(failure),
                                ),
                            )
                        }
                }
                val result = installer.installLocalZipWithDependencyTransaction(
                    openStream = { staged.file.inputStream() },
                    replaceUserSkill = replaceUserSkill,
                    expectedReplacementId = expectedReplacementId,
                    expectedArchiveSha256 = archiveSha256,
                    dependencyOwners = mapOf(candidate.id to preparation.rootEdges),
                    dependencyTransaction = transaction.transaction,
                    beforeCommit = { result ->
                        provenanceStore.recordAll(result.installed.map { skill ->
                            SkillProvenance(
                                skillId = skill.id,
                                sourceId = "local-zip",
                                sourceName = "本地导入",
                                sourceType = "local_zip",
                                archiveSha256 = archiveSha256,
                            )
                        })
                    },
                    isCancelled = cancelled,
                )
                transaction.finish(result)
                result
            } catch (failure: Throwable) {
                transaction.abandon()
                throw failure
            }
            result
        } finally {
            staged.file.delete()
        }
    }

    private suspend fun installRepository(
        item: SkillMarketItem,
        replaceSkillId: String?,
        isCancelled: () -> Boolean,
        resolveDependencies: Boolean,
        parentTransaction: SkillDependencyTransactionJournal? = null,
        dependencySkillId: String? = null,
        admittedEdges: Set<String> = emptySet(),
    ): SkillMarketInstallOutcome {
        val path = item.path?.trim().orEmpty()
        if (path.isBlank()) return SkillMarketInstallOutcome.Failure("来源缺少 Skill 路径")
        return archives.withRepositoryArchive(item) { archive, commitSha ->
            val inspection = installer.inspectRepositoryZip({ archive.inputStream() }, isCancelled)
            if (inspection is SkillArchiveInspectionResult.Failure) {
                return SkillMarketInstallOutcome.Failure(inspection.error.message)
            }
            inspection as SkillArchiveInspectionResult.Success
            val inspectedDigest = inspection.archiveSha256
                ?: return SkillMarketInstallOutcome.Failure("归档摘要不可用")
            if (item.archiveSha256 != null && !inspectedDigest.equals(item.archiveSha256, ignoreCase = true)) {
                return SkillMarketInstallOutcome.Failure("归档摘要不匹配")
            }
            val candidate = inspection.candidates
                .singleOrNull { it.relativePath == path.removeSuffix("/") }
                ?: return SkillMarketInstallOutcome.Failure("归档中未找到对应 Skill")
            if (candidate.id != item.skillId || (dependencySkillId != null &&
                    candidate.skillDependencies.any { it.declarationProblem != null || it.id !in admittedEdges })) {
                return SkillMarketInstallOutcome.Failure("Skill 归档与依赖计划不匹配")
            }
            val preparation = if (resolveDependencies) {
                prepareDependencies(candidate.id, candidate.skillDependencies, isCancelled)
            } else {
                DependencyPreparation(rootEdges = admittedEdges, transaction = parentTransaction?.let {
                    DependencyTransactionHandle(it, index)
                })
            }
            preparation.failure?.let { return SkillMarketInstallOutcome.Failure(it) }
            val transaction = preparation.transaction
                ?: DependencyTransactionHandle(null, index)
            try {
                var success: SkillMarketInstallOutcome.Success? = null
                val result = installer.installRepositoryZipWithDependencyTransaction(
                    openStream = { archive.inputStream() },
                    selectedPaths = listOf(path),
                    replaceUserSkills = replaceSkillId != null,
                    expectedReplacementIds = replaceSkillId?.let(::setOf).orEmpty(),
                    expectedArchiveSha256 = inspectedDigest,
                    dependencyOwners = mapOf(candidate.id to preparation.rootEdges),
                    dependencyTransaction = transaction.transaction,
                    dependencySkillId = dependencySkillId,
                    beforeCommit = { installed ->
                        success = applyInstallResult(
                            result = installed,
                            item = item,
                            commitSha = commitSha,
                            extraSetupWarnings = preparation.warnings,
                            dependencyTransaction = transaction.transaction,
                        )
                    },
                    isCancelled = isCancelled,
                )
                val outcome = if (result is SkillInstallResult.Success) checkNotNull(success) else installFailure(result)
                if (dependencySkillId == null) transaction.finish(result, outcome)
                outcome
            } catch (failure: Throwable) {
                if (dependencySkillId == null) transaction.abandon()
                throw failure
            }
        }
    }

    private suspend fun installHttp(
        item: SkillMarketItem,
        replaceSkillId: String?,
        isCancelled: () -> Boolean,
        resolveDependencies: Boolean,
        parentTransaction: SkillDependencyTransactionJournal? = null,
        dependencySkillId: String? = null,
        admittedEdges: Set<String> = emptySet(),
    ): SkillMarketInstallOutcome {
        val download = archives.downloadHttpArchive(item, isCancelled)
        return try {
            // On Android the open file remains readable even if cache cleanup unlinks its path
            // during dependency admission. The installer still verifies the bytes it materializes.
            download.file.inputStream().use { archiveStream ->
                val inspection = installer.inspectLocalZip({ download.file.inputStream() }, isCancelled)
                if (inspection is SkillArchiveInspectionResult.Failure) {
                    return SkillMarketInstallOutcome.Failure(inspection.error.message)
                }
                inspection as SkillArchiveInspectionResult.Success
                val candidate = inspection.candidates.single()
                if (candidate.id != item.skillId || inspection.archiveSha256 != download.sha256) {
                    return SkillMarketInstallOutcome.Failure("Skill 归档与目录不匹配")
                }
                val declarations = (SkillDependencyParser.parseList(item.dependencies) + candidate.skillDependencies).distinct()
                if (dependencySkillId != null && declarations.any { it.declarationProblem != null || it.id !in admittedEdges }) {
                    return SkillMarketInstallOutcome.Failure("Skill 归档与依赖计划不匹配")
                }
                val preparation = if (resolveDependencies) {
                    prepareDependencies(item.skillId, declarations, isCancelled)
                } else {
                    DependencyPreparation(rootEdges = admittedEdges, transaction = parentTransaction?.let {
                        DependencyTransactionHandle(it, index)
                    })
                }
                preparation.failure?.let { return SkillMarketInstallOutcome.Failure(it) }
                val transaction = preparation.transaction
                    ?: DependencyTransactionHandle(null, index)
                try {
                    var success: SkillMarketInstallOutcome.Success? = null
                    val result = installer.installLocalZipWithDependencyTransaction(
                        openStream = { archiveStream },
                        replaceUserSkill = replaceSkillId != null,
                        expectedReplacementId = replaceSkillId,
                        expectedArchiveSha256 = download.sha256,
                        dependencyOwners = mapOf(item.skillId to preparation.rootEdges),
                        dependencyTransaction = transaction.transaction,
                        dependencySkillId = dependencySkillId,
                        beforeCommit = { installed ->
                            success = applyInstallResult(
                                result = installed,
                                item = item,
                                commitSha = null,
                                archiveSha256 = download.sha256,
                                extraSetupWarnings = preparation.warnings,
                                dependencyTransaction = transaction.transaction,
                            )
                        },
                        isCancelled = isCancelled,
                    )
                    val outcome = if (result is SkillInstallResult.Success) checkNotNull(success) else installFailure(result)
                    if (dependencySkillId == null) transaction.finish(result, outcome)
                    outcome
                } catch (failure: Throwable) {
                    if (dependencySkillId == null) transaction.abandon()
                    throw failure
                }
            }
        } finally {
            download.file.delete()
        }
    }

    private fun applyInstallResult(
        result: SkillInstallResult.Success,
        item: SkillMarketItem,
        commitSha: String?,
        archiveSha256: String? = item.archiveSha256,
        extraSetupWarnings: List<String> = emptyList(),
        dependencyTransaction: SkillDependencyTransactionJournal? = null,
    ): SkillMarketInstallOutcome.Success {
        val installedAt = System.currentTimeMillis()
        val refreshed = index.withMutationLock(
            excludedRecoveryDirectories = dependencyTransaction?.operationDirectory?.let(::setOf).orEmpty(),
        ) {
            index.listSkillsForManagement(forceRefresh = true)
        }
        val missingRequirements = runCatching(captureMissingRequirements).getOrElse {
            it.rethrowMarketCancellation()
            null
        }
        val paused = mutableSetOf<String>()
        val warnings = mutableListOf<String>()
        if (missingRequirements != null) {
            result.installed.forEach { installed ->
                val entry = refreshed.single { it.id == installed.id && it.installed }
                val missing = missingRequirements(entry.dependencies)
                if (missing.isNotEmpty() && entry.enabled) {
                    pauseInstalled(entry.id, dependencyTransaction)
                    paused += entry.id
                    warnings += "${entry.name} 缺少：${missing.joinToString()}"
                }
            }
        } else {
            warnings += "依赖状态暂时无法读取，Skill 已安装但建议在 Skill 管理中复核"
        }
        if (extraSetupWarnings.isNotEmpty()) {
            result.installed.forEach { installed ->
                val entry = refreshed.single { it.id == installed.id && it.installed }
                if (entry.enabled && entry.id !in paused) pauseInstalled(entry.id, dependencyTransaction)
                paused += entry.id
                warnings += extraSetupWarnings
            }
        }
        provenanceStore.recordAll(
            result.installed.map { installed ->
                SkillProvenance(
                    skillId = installed.id,
                    sourceId = item.sourceId,
                    sourceName = item.sourceName,
                    sourceType = item.sourceType,
                    repository = item.repository,
                    ref = commitSha ?: item.ref,
                    path = item.path,
                    archiveSha256 = installed.archiveSha256 ?: archiveSha256,
                    version = item.version,
                    installedAt = installedAt,
                )
            },
        )
        return SkillMarketInstallOutcome.Success(
            skills = result.installed,
            setupRequiredSkillIds = paused,
            prerequisiteWarnings = warnings.take(8),
        )
    }

    private fun installFailure(result: SkillInstallResult): SkillMarketInstallOutcome = when (result) {
        is SkillInstallResult.Success -> error("Missing Skill installation metadata")
        is SkillInstallResult.Conflict -> SkillMarketInstallOutcome.Conflict(result.conflicts)
        is SkillInstallResult.Failure -> SkillMarketInstallOutcome.Failure(
            result.error.message,
            result.recoveryRequired,
        )
    }

    private fun pauseInstalled(id: String, transaction: SkillDependencyTransactionJournal?) {
        index.withMutationLock(excludedRecoveryDirectories = transaction?.operationDirectory?.let(::setOf).orEmpty()) {
            check(!index.setSkillEnabled(id, false).enabled)
        }
    }

    private companion object {
        val LOCAL_SHA256 = Regex("[a-f0-9]{64}")
    }
}

internal fun boundedMessage(failure: Throwable): String {
    val raw = failure.message?.trim().orEmpty()
    return raw.ifBlank { "来源暂时不可用" }.lineSequence().first().take(300)
}


internal fun Throwable.rethrowMarketCancellation() {
    if (this is CancellationException || this is RunStopSignal || this is Error) throw this
}

internal val MARKET_COMMIT_SHA = Regex("[a-f0-9]{40}")
