package io.github.mangi.nexo.data.repository

import android.content.Context
import android.net.Uri
import io.github.mangi.nexo.agent.model.ModelHttpTransport
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.model.Model
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val MAX_ARTIFACT_BYTES = MAX_LOCAL_MODEL_BYTES
internal const val PROVIDER_ID = "nexo-local-model-runtime"
internal const val PREFS = "nexo_local_models"
internal const val INDEX_FILE = "index-v1.json"
internal const val MODELS_DIR = "models"
internal const val DOWNLOADS_DIR = "downloads"
internal const val DOWNLOAD_ID_PREFIX = "lm-"
internal const val PART_META_SUFFIX = ".meta"
internal const val ACTIVE_STATE_GRACE_MS = 30_000L
internal const val STALE_PART_RETENTION_MS = 6L * 60 * 60 * 1000
internal const val MAX_MNN_TREE_ITEMS = 10_000
const val DOWNLOAD_WORK_NAME = "nexo-local-model-download"

abstract class LocalModelStore(
    internal val providers: LocalModelProviders,
    internal val archives: LocalModelArchives,
    private val work: LocalModelWork,
) {
    val BUILTIN_LITERT_ENDPOINT = "http://127.0.0.1:9379/v1"
    val BUILTIN_PROVIDER_ID = "nexo-local-model-runtime-builtin"
    val BUILTIN_GGUF_ENDPOINT = "http://127.0.0.1:9380/v1"
    val BUILTIN_GGUF_PROVIDER_ID = "nexo-local-model-runtime-gguf"
    val BUILTIN_MNN_ENDPOINT = "http://127.0.0.1:9381/v1"
    val BUILTIN_MNN_PROVIDER_ID = "nexo-local-model-runtime-mnn"
    internal val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }
    internal val catalogLock = Any()
    internal val mutableModels = MutableStateFlow<List<LocalModelRecord>>(emptyList())
    @Volatile
    private var applicationContext: Context? = null
    @Volatile
    private var catalogContext: Context? = null

    val models: StateFlow<List<LocalModelRecord>> = mutableModels.asStateFlow()
    internal val transfer = Mutex()
    private val queue = Mutex()
    internal val downloads = LocalModelDownloadStatus()
    val download = downloads.state
    val downloadStatus = downloads.status

    fun record(recordId: String): LocalModelRecord? =
        mutableModels.value.firstOrNull { it.id == recordId }

    fun recordsForAbility(input: String? = null, output: String? = null): List<LocalModelRecord> =
        mutableModels.value.filter { record ->
            (input == null || input in record.inputModalities) &&
                (output == null || output in record.outputModalities)
        }

    /** Binds the process context without reading the catalog; callers can load the catalog lazily. */
    fun bind(context: Context) {
        val app = context.applicationContext
        if (applicationContext !== app) applicationContext = app
    }

    fun init(context: Context) {
        val app = context.applicationContext
        bind(app)
        if (catalogContext === app) return
        synchronized(catalogLock) {
            if (catalogContext === app) return
            reloadCatalogLocked(app)
            downloads.restore(app)
        }
    }

    fun defaultDownloadUrl(context: Context): String =
        preferences(context).getString("default_download_url", null)
            ?.takeIf(String::isNotBlank)
            ?: LocalModelPreset.Qwen3DynamicInt4.url

    fun setDefaultDownloadUrl(context: Context, url: String) {
        preferences(context).edit().putString("default_download_url", url.trim()).apply()
    }

    /**
     * Parses Google AI Edge Gallery's `model_allowlist.json` schema (`models` array of
     * `{name, modelId, modelFile, sizeInBytes, estimatedPeakMemoryInBytes, ...}`) into Nexo presets.
     */
    fun parseGalleryAllowlistJson(rawJson: String): List<LocalModelPreset> = runCatching {
        val root = org.json.JSONObject(rawJson)
        val array = root.optJSONArray("models") ?: return emptyList()
        buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val name = item.optString("name").trim()
                val modelId = item.optString("modelId").trim().trim('/')
                val modelFile = item.optString("modelFile").trim().trimStart('/')
                if (name.isBlank() || modelId.isBlank() || modelFile.isBlank()) continue
                val explicitUrl = item.optString("downloadUrl").trim()
                val primaryUrl = explicitUrl.ifBlank {
                    "https://hf-mirror.com/$modelId/resolve/main/$modelFile"
                }
                val fallback = listOfNotNull(
                    "https://huggingface.co/$modelId/resolve/main/$modelFile".takeIf { it != primaryUrl },
                )
                val sizeBytes = item.optLong("sizeInBytes", -1L).takeIf { it > 0L }
                val sha = item.optString("sha256").trim().takeIf { it.length == 64 }
                val modalities = buildList {
                    add(Model.TEXT_MODALITY)
                    val taskTypes = item.optJSONArray("taskTypes")
                    val hasVision = item.optBoolean("llmSupportImage", false) ||
                        (0 until (taskTypes?.length() ?: 0)).any {
                            taskTypes?.optString(it)?.contains("image", ignoreCase = true) == true
                        }
                    if (hasVision) add(Model.IMAGE_MODALITY)
                }
                add(
                    LocalModelPreset(
                        id = "${modelId.replace('/', '-')}-$modelFile".lowercase(),
                        url = primaryUrl,
                        fallbackUrls = fallback,
                        expectedSizeBytes = sizeBytes,
                        expectedSha256 = sha,
                        license = item.optString("license").ifBlank { "Community" },
                        inputModalities = modalities,
                        outputModalities = listOf(Model.TEXT_MODALITY),
                        displayName = name,
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    fun presetFor(url: String): LocalModelPreset? =
        LocalModelPreset.all.firstOrNull { preset -> url.trim() in preset.downloadUrls }

    suspend fun refresh() = withContext(Dispatchers.IO) {
        val context = requireContext()
        synchronized(catalogLock) {
            reloadCatalogLocked(context)
            downloads.restore(context)
        }
        queue.withLock {
            if (!downloads.stale(context)) return@withLock
            try {
                if (!work.active(context)) downloads.interruptStale(context)
            } catch (failure: Exception) {
                failure.rethrowStop()
                AndroidAgentLogger.warn("Local model work status unavailable: ${failure.javaClass.simpleName}")
            }
        }
        if (transfer.tryLock()) {
            try {
                cleanupStaleDownloads(context)
            } finally {
                transfer.unlock()
            }
        }
    }

    suspend fun startDownload(
        context: Context,
        displayName: String,
        sourceUrl: String,
    ): String = withContext(Dispatchers.IO) {
        init(context)
        val appContext = context.applicationContext
        val safeName = displayName.trim().ifBlank { "local-model" }.take(120)
        val validated = validateDownloadUrl(sourceUrl)
        val preset = presetFor(validated)
        val id = downloadIdFor(validated)
        queue.withLock {
            if (work.active(appContext)) {
                val current = download.value
                if (current.id == id && current.stage in activeStages) return@withLock id
                throw LocalModelException("已有模型下载任务正在进行，请先取消或等待其完成")
            }
            val next = LocalModelDownloadState(
                id = id,
                displayName = safeName,
                stage = LocalModelDownloadStage.QUEUED,
                message = "queued",
                workName = DOWNLOAD_WORK_NAME,
                sourceUrl = validated,
            )
            val owner = UUID.randomUUID()
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            downloads.begin(appContext, next, owner)
            try {
                work.enqueue(appContext, next, preset, owner)
                if (downloads.cancelled(owner)) work.cancel(appContext, owner)
            } catch (failure: Exception) {
                downloads.reject(appContext, owner)
                failure.rethrowStop()
                throw LocalModelException("无法启动下载任务：${failure.message.orEmpty().take(160)}", cause = failure)
            }
            id
        }
    }

    fun cancelDownload(context: Context) {
        init(context)
        downloads.cancel(context.applicationContext, work)
    }

    fun clearFinishedDownload(context: Context) {
        init(context)
        downloads.clear(context)
    }

    fun updateDownloadProgress(
        owner: UUID,
        context: Context,
        id: String,
        displayName: String,
        stage: LocalModelDownloadStage,
        bytesDownloaded: Long,
        totalBytes: Long?,
        message: String? = null,
        sourceUrl: String? = download.value.sourceUrl,
    ) = downloads.update(context, id, owner, LocalModelDownloadState(
        id, displayName, stage, bytesDownloaded, totalBytes, message, DOWNLOAD_WORK_NAME, sourceUrl,
    ))

    fun completeDownload(context: Context, downloadId: String, owner: UUID, state: LocalModelDownloadState) =
        downloads.update(context, downloadId, owner, state.copy(stage = LocalModelDownloadStage.COMPLETED))

    suspend fun importUri(context: Context, uri: Uri): LocalModelRecord = importFile(context, uri)
    suspend fun importMnnTreeUri(context: Context, treeUri: Uri): LocalModelRecord = importTree(context, treeUri)

    suspend fun performDownload(
        context: Context,
        id: String,
        displayName: String,
        sourceUrl: String,
        expectedSize: Long?,
        expectedSha: String?,
        license: String?,
        inputModalities: List<String>,
        outputModalities: List<String>,
        onProgress: suspend (downloaded: Long, total: Long?) -> Unit,
    ): LocalModelRecord = transfer.withLock {
        downloadArtifact(context, id, displayName, sourceUrl, expectedSize, expectedSha,
            license, inputModalities, outputModalities, onProgress)
    }

    fun validateDownloadUrl(raw: String): String {
        val cleaned = raw.trim()
        val url = cleaned.toHttpUrlOrNull() ?: throw IllegalArgumentException("模型下载地址格式无效")
        require(url.scheme == "https" || url.scheme == "http") { "下载地址必须使用 HTTP 或 HTTPS" }
        require(url.isHttps || ModelHttpTransport.isLoopbackHttp(url)) {
            "非本机模型下载地址必须使用 HTTPS"
        }
        require(url.username.isEmpty() && url.password.isEmpty()) { "下载地址不能包含账号或密码" }
        require(url.fragment == null) { "下载地址不能包含 # 片段" }
        require(LocalModelFiles.formatFromUrl(cleaned) != null) { "下载地址必须指向受支持的模型文件" }
        return url.toString()
    }

    fun validateServiceEndpoint(raw: String): String = localServiceEndpoint(raw)

    /** 下载 id 由规范化地址决定：同一模型重复点击只会续传，不会再起第二份并行下载。 */
    fun downloadIdFor(url: String): String =
        DOWNLOAD_ID_PREFIX + LocalModelFiles.shortHash(url.trim(), 20)

    fun builtInDescriptor(recordId: String): BuiltinLocalModelDescriptor? {
        val context = requireContext()
        val record = mutableModels.value.firstOrNull { it.id == recordId } ?: return null
        if (record.format != LocalModelFormat.LITERT_LM) return null
        return BuiltinLocalModelDescriptor(
            record = record,
            file = artifactFile(context, record),
            settings = record.runtimeSettings.validated(),
        )
    }

    fun ggufDescriptor(recordId: String): BuiltinLocalModelDescriptor? {
        val context = requireContext()
        val record = mutableModels.value.firstOrNull { it.id == recordId } ?: return null
        if (record.format != LocalModelFormat.GGUF) return null
        return BuiltinLocalModelDescriptor(
            record = record,
            file = artifactFile(context, record),
            settings = record.runtimeSettings.validated(),
        )
    }

    fun mnnDescriptor(recordId: String): BuiltinMnnModelDescriptor? {
        val context = requireContext()
        val record = mutableModels.value.firstOrNull { it.id == recordId } ?: return null
        if (record.format != LocalModelFormat.MNN) return null
        return BuiltinMnnModelDescriptor(
            record = record,
            directory = artifactFile(context, record),
            settings = record.runtimeSettings.validated(),
        )
    }

    /** Called after a download is committed. Failures must not turn a completed file into a
     * failed download, so auto-connect is best-effort and remains visible in model settings. */
    suspend fun autoActivateBuiltInIfConfigured(recordId: String) {
        val record = mutableModels.value.firstOrNull { it.id == recordId } ?: return
        if (record.format !in setOf(LocalModelFormat.LITERT_LM, LocalModelFormat.GGUF, LocalModelFormat.MNN) ||
            !record.runtimeSettings.autoConnect
        ) return
        try {
            activateBuiltInRuntime(recordId)
        } catch (failure: Exception) {
            failure.rethrowStop()
            AndroidAgentLogger.warn("Local model auto-activation failed: ${failure.javaClass.simpleName}")
        }
    }

    suspend fun delete(context: Context, recordId: String) = removeArtifact(context, recordId)
    suspend fun verify(recordId: String): LocalModelRecord = verifyArtifact(recordId)

    suspend fun recordBenchmark(
        recordId: String,
        result: LocalModelPerformanceResult,
    ): LocalModelRecord = withContext(Dispatchers.IO) {
        mutateRecord(recordId) { it.copy(lastBenchmark = result) }
    }

    suspend fun bindToProvider(
        recordId: String,
        endpoint: String,
        serverModelId: String,
        contextWindow: Int,
        supportsTools: Boolean,
        supportsVision: Boolean,
        forcedProviderId: String? = null,
    ): LocalModelBinding = bindRuntime(recordId, endpoint, serverModelId, contextWindow,
        supportsTools, supportsVision, forcedProviderId)

    suspend fun activateBuiltInRuntime(recordId: String): LocalModelBinding = activateRuntime(recordId)
    suspend fun selectBuiltInRuntime(recordId: String, expectedRevision: Long) = selectRuntime(recordId, expectedRevision)
    suspend fun updateRuntimeSettings(
        recordId: String,
        transform: (LocalModelRuntimeSettings) -> LocalModelRuntimeSettings,
    ) = withContext(Dispatchers.IO) { changeRuntimeSettings(recordId, transform) }

    internal fun mutateRecord(id: String, transform: (LocalModelRecord) -> LocalModelRecord): LocalModelRecord {
        val context = requireContext()
        return withCatalogWrite(context) {
            val current = readCatalog(context)
            val old = current.models.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("本地模型记录不存在")
            val updatedRecord = transform(old)
            val updated = current.copy(models = current.models.map { if (it.id == id) updatedRecord else it })
            writeCatalog(context, updated)
            mutableModels.value = updated.models.sortedByDescending { it.installedAt }
            updatedRecord
        }
    }

    private fun catalogDisk(context: Context) = LocalModelCatalogDisk(dataDirectory(context).resolve(INDEX_FILE), json)

    private fun reloadCatalogLocked(context: Context) {
        try {
            mutableModels.value = readCatalog(context).models.sortedByDescending { it.installedAt }
            catalogContext = context.applicationContext
        } catch (failure: LocalModelException) {
            // Retain the in-memory snapshot and retry on the next initialization or refresh.
            catalogContext = null
            AndroidAgentLogger.warn("Local model catalog unavailable: ${failure.cause?.javaClass?.simpleName}")
        }
    }

    internal fun readCatalog(context: Context): LocalModelCatalog = catalogDisk(context).read().let { catalog ->
        catalog.copy(version = 2, models = catalog.models.map(::normalizePresetMetadata))
    }

    internal fun <T> withCatalogWrite(context: Context, action: () -> T): T = synchronized(catalogLock) {
        catalogDisk(context).exclusiveWrite(action)
    }

    /**
     * Older catalogs could reuse an existing file and keep the default text-only modality
     * metadata. That made speech packages appear in the chat model selector and sent them to the
     * LLM loader. Repair known artifacts from their immutable preset identity on every catalog
     * read; custom imports remain untouched.
     */
    internal fun normalizePresetMetadata(record: LocalModelRecord): LocalModelRecord {
        val preset = presetForRecord(record) ?: return record
        return record.copy(
            sourceUrl = record.sourceUrl?.takeIf(String::isNotBlank) ?: preset.url,
            license = record.license?.takeIf(String::isNotBlank) ?: preset.license.takeIf(String::isNotBlank),
            inputModalities = preset.inputModalities.distinct(),
            outputModalities = preset.outputModalities.distinct(),
        )
    }

    fun presetForRecord(record: LocalModelRecord): LocalModelPreset? {
        record.sourceUrl?.let(::presetFor)?.let { return it }
        record.archiveSha256?.let { archive -> LocalModelPreset.all.firstOrNull { it.expectedSha256?.equals(archive, true) == true }?.let { return it } }
        if (!record.sha256.isBlank()) {
            LocalModelPreset.all.firstOrNull { preset ->
                preset.expectedSha256?.equals(record.sha256, ignoreCase = true) == true
            }?.let { return it }
        }
        val identities = buildSet {
            add(record.id)
            add(record.fileName.substringAfter('-', record.fileName))
            add(record.fileName)
        }.filter(String::isNotBlank)
        return LocalModelPreset.all.firstOrNull { preset ->
            val artifactName = preset.url.substringBefore('?').substringAfterLast('/')
            identities.any { identity ->
                identity.equals(artifactName, ignoreCase = true) ||
                    identity.equals(preset.id, ignoreCase = true) ||
                    identity.endsWith(artifactName, ignoreCase = true) ||
                    identity.equals(preset.displayName, ignoreCase = true)
            }
        }
    }

    internal fun writeCatalog(context: Context, catalog: LocalModelCatalog) = catalogDisk(context).write(catalog)

    fun artifactFile(context: Context, record: LocalModelRecord): File =
        LocalModelFiles.child(modelDirectory(context), record.fileName)

    internal fun requireContext(): Context = requireNotNull(applicationContext) { "LocalModelRepository.init(context) 未调用" }
}

internal fun dataDirectory(context: Context) = LocalModelFiles.directory(context.filesDir, "local_models")
internal fun modelDirectory(context: Context) = LocalModelFiles.directory(dataDirectory(context), MODELS_DIR)
internal fun downloadDirectory(context: Context) = LocalModelFiles.directory(dataDirectory(context), DOWNLOADS_DIR)
internal fun preferences(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

internal fun Exception.rethrowStop() {
    if (this is CancellationException || this is InterruptedException || this is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw this
}
