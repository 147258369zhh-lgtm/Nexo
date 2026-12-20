package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.tool.ToolPreconditionException
import io.github.mangi.nexo.data.repository.GeneratedFilesArchive
import io.github.mangi.nexo.data.repository.CustomExportArtifacts
import io.github.mangi.nexo.core.StoragePressure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.file.Files
import java.util.UUID
import io.github.mangi.nexo.data.repository.GeneratedFilesArchiveSettingsStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class Plugin2AgentCommands(
    private val runtime: (Context) -> Plugin2Runtime,
    private val captureActiveCheck: () -> (() -> Unit),
    private val inspectPage: (Context, JSONObject) -> AgentToolProtocol.ToolResult,
    private val openPage: (Context, String, String) -> JSONObject,
) {
    suspend fun executeResult(
        context: Context,
        args: JSONObject,
        prepared: Map<String, GitHubPluginProject> = emptyMap(),
    ): AgentToolProtocol.ToolResult {
        val action = args.optString("action").trim().lowercase()
        if (action == "inspect") {
            return inspectPage(context, args)
        }
        return AgentToolProtocol.ToolResult(execute(context, args, prepared))
    }

    suspend fun execute(context: Context, args: JSONObject, prepared: Map<String, GitHubPluginProject> = emptyMap()): String {
        val manager = runtime(context)
        val store = manager.store
        val action = args.optString("action").trim().lowercase()
        val pluginId = args.optString("plugin_id").trim()
        val checkActive = captureActiveCheck()
        return when (action) {
            "list" -> plugin2InventoryJson(store)

            "scaffold" -> {
                require(Plugin2ManifestParser.isValidId(pluginId)) { "plugin_id 格式应为 publisher.name，例如 dev.notes" }
                val title = args.optString("title").trim().ifBlank { pluginId.substringAfter('.') }
                val template = args.optString("template", "ui-app").trim().ifBlank { "ui-app" }
                val folderName = Plugin2Development.safeFolderName(pluginId)
                val dir = File(store.devRoot, folderName)
                require(template in Plugin2Scaffold.TEMPLATES) { "不支持的脚手架模板：$template" }
                if (!dir.mkdir()) {
                    throw ToolPreconditionException(
                        "PLUGIN2_DIR_EXISTS",
                        "开发目录已存在，继续编辑原目录，勿重新生成覆盖草稿：${dir.absolutePath}",
                    )
                }
                Plugin2Scaffold.create(dir, pluginId, title, template)
                val report = Plugin2Validator.validateDirectory(dir, store.devRoot)
                val entryFiles = Plugin2Development.expectedEntryFiles(report.manifest, template)
                JSONObject()
                    .put("ok", report.ok)
                    .put("status", "draft")
                    .put("starter_only", true)
                    .put("operational", false)
                    .put("plugin_id", pluginId)
                    .put("template", template)
                    .put("dev_dir", dir.absolutePath)
                    .put("manifest", File(dir, "plugin.json").absolutePath)
                    .put("entry_files", JSONArray(entryFiles))
                    .put("validation", report.toJson())
                    .put(
                        "next_step",
                        "这是示例骨架。请编辑入口与逻辑文件（${entryFiles.joinToString("、")}）实现真实业务后再 install；仅改名或保留占位代码会触发 PLUGIN2_STARTER_ONLY。",
                    )
                    .toString(2)
            }

            "validate" -> {
                val dir = Plugin2Development.resolveSourceDir(store, args.optString("path").trim(), pluginId)
                val report = Plugin2Validator.validateDirectory(dir, store.devRoot)
                report.toJson()
                    .put("verification", "static_validation_only")
                    .put("starter_only", report.ok && Plugin2Scaffold.isStarterOnly(dir))
                    .toString(2)
            }

            "audit" -> {
                val existing = pluginId.takeIf(String::isNotBlank)?.let(store::findRecord)
                val dir = if (existing != null && args.optString("path").isBlank()) {
                    File(existing.installDir)
                } else {
                    Plugin2Development.resolveSourceDir(store, args.optString("path").trim(), pluginId)
                }
                val sourceKind = args.optString("source_kind").trim()
                    .ifBlank { existing?.sourceKind ?: "dev" }
                val audit = Plugin2SecurityAuditor.auditDirectory(dir, sourceKind, existing?.manifest)
                Plugin2SecurityAuditor.toJson(audit).put("ok", true).toString(2)
            }

            "install" -> {
                if (args.has("prepared_project")) {
                    val project = prepared[args.getString("prepared_project")] ?: error("请重新检查并准备所选插件项目")
                    require(!args.has("path") && project.manifest.id == pluginId) { "安装目标与已准备的插件不一致" }
                    checkActive()
                    val proof = manager.samples.verifyPreparedProject(project, args.optJSONObject("sample"))
                    val (installed, changed) = store.installGitHubProject(project, checkActive)
                    if (changed) manager.dispatchObserveHook(Plugin2HookEvents.PLUGIN_INSTALLED,
                        JSONObject().put("pluginId", installed.id).put("version", installed.version))
                    return JSONObject().put("ok", true).put("installed_id", installed.id).put("version", installed.version)
                        .withInstallationStatus(installed, store.isSafeMode()).put("source", installed.sourcePath)
                        .put("verification", proof).put("reused", !changed).toString()
                }
                val dir = Plugin2Development.resolveSourceDir(store, args.optString("path").trim(), pluginId)
                checkActive()
                val draft = Plugin2Development.prepareDevelopment(dir, pluginId.ifEmpty { null }, args.optJSONObject("sample"), manager.samples::verifyDevelopmentSample)
                val installed = store.installVerifiedDevelopment(dir, draft.digest, checkActive)
                val safeMode = store.isSafeMode()
                manager.dispatchObserveHook(
                    Plugin2HookEvents.PLUGIN_INSTALLED,
                    JSONObject().put("pluginId", installed.id).put("version", installed.version),
                )
                JSONObject()
                    .put("ok", true)
                    .put("installed_id", installed.id)
                    .put("version", installed.version)
                    .withInstallationStatus(installed, safeMode)
                    .put("verification", draft.verification)
                    .put("capabilities", JSONArray(installed.manifest.permissionSummaryLines()))
                    .put(
                        "_nexo_ui",
                        JSONObject()
                            .put("title", "${installed.manifest.name.resolve()} v${installed.version}")
                            .put("subtitle", if (installed.isOperational(safeMode)) "已安装（dev 热重载就绪）"
                                else "已安装，当前不可调用")
                            .put("badge", "INSTALLED")
                            .put(
                                "metrics",
                                JSONArray()
                                    .put(JSONObject().put("label", "工具").put("value", installed.manifest.contributes.tools.size.toString()))
                                    .put(JSONObject().put("label", "界面入口").put("value", installed.manifest.contributes.uiEntries.size.toString()))
                                    .put(JSONObject().put("label", "屏幕接管").put("value", installed.manifest.contributes.screens.size.toString())),
                            ),
                    )
                    .toString(2)
            }

            "reload" -> {
                require(pluginId.isNotEmpty()) { "reload 需要提供 plugin_id" }
                checkActive()
                val current = store.findRecord(pluginId)
                    ?: throw ToolPreconditionException("PLUGIN2_NOT_FOUND", "未安装插件：$pluginId")
                val source = File(current.sourcePath)
                if (!source.isDirectory) {
                    throw ToolPreconditionException("PLUGIN2_DIR_NOT_FOUND", "找不到原始开发目录（仅本地开发目录支持热重载）：${current.sourcePath}")
                }
                val draft = Plugin2Development.prepareDevelopment(source, pluginId, args.optJSONObject("sample"), manager.samples::verifyDevelopmentSample)
                val reloaded = store.reload(pluginId, draft.digest, checkActive)
                // The inventory revision already retires workers owned by the previous installed copy.
                JSONObject()
                    .put("ok", true)
                    .put("plugin_id", reloaded.id)
                    .put("version", reloaded.version)
                    .put("reloaded_at", reloaded.updatedAt)
                    .withInstallationStatus(reloaded, store.isSafeMode())
                    .put("verification", draft.verification)
                    .toString(2)
            }

            "rollback" -> {
                require(pluginId.isNotEmpty()) { "rollback 需要提供 plugin_id" }
                if (store.findRecord(pluginId) == null) {
                    throw ToolPreconditionException("PLUGIN2_NOT_FOUND", "未安装插件：$pluginId")
                }
                manager.stopWorker(pluginId)
                val ver = args.optString("version").trim().takeIf(String::isNotEmpty)
                val rolled = runCatching { store.rollback(pluginId, ver) }.getOrElse { err ->
                    throw ToolPreconditionException("PLUGIN2_ROLLBACK_FAILED", err.message ?: "无法回滚插件版本")
                }
                JSONObject()
                    .put("ok", true)
                    .put("plugin_id", rolled.id)
                    .put("version", rolled.version)
                    .withInstallationStatus(rolled, store.isSafeMode())
                    .put("available_snapshots", JSONArray(store.listSnapshots(pluginId)))
                    .toString(2)
            }

            "enable" -> {
                require(pluginId.isNotEmpty()) { "enable 需要提供 plugin_id" }
                if (store.findRecord(pluginId) == null) {
                    throw ToolPreconditionException("PLUGIN2_NOT_FOUND", "未安装插件：$pluginId")
                }
                val rec = store.setEnabled(pluginId, true)
                manager.dispatchObserveHook(Plugin2HookEvents.PLUGIN_ENABLED, JSONObject().put("pluginId", pluginId))
                JSONObject().put("ok", true).put("plugin_id", rec.id).withInstallationStatus(rec, store.isSafeMode()).toString(2)
            }

            "disable" -> {
                require(pluginId.isNotEmpty()) { "disable 需要提供 plugin_id" }
                if (store.findRecord(pluginId) == null) {
                    throw ToolPreconditionException("PLUGIN2_NOT_FOUND", "未安装插件：$pluginId")
                }
                manager.stopWorker(pluginId)
                val rec = store.setEnabled(pluginId, false)
                manager.dispatchObserveHook(Plugin2HookEvents.PLUGIN_DISABLED, JSONObject().put("pluginId", pluginId))
                JSONObject().put("ok", true).put("plugin_id", rec.id).withInstallationStatus(rec, store.isSafeMode()).toString(2)
            }

            "uninstall" -> {
                require(pluginId.isNotEmpty()) { "uninstall 需要提供 plugin_id" }
                if (store.findRecord(pluginId) == null) {
                    val draftDir = File(store.devRoot, Plugin2Development.safeFolderName(pluginId))
                    val detail = if (draftDir.isDirectory) {
                        "插件 $pluginId 尚未正式安装（当前仅存在未安装的开发草稿目录 ${draftDir.absolutePath}）"
                    } else {
                        "未安装插件：$pluginId"
                    }
                    throw ToolPreconditionException("PLUGIN2_NOT_INSTALLED", detail)
                }
                manager.uninstallApp(pluginId)
                manager.dispatchObserveHook(Plugin2HookEvents.PLUGIN_UNINSTALLED, JSONObject().put("pluginId", pluginId))
                JSONObject().put("ok", true).put("uninstalled", pluginId).toString(2)
            }

            "permissions" -> {
                require(pluginId.isNotEmpty()) { "permissions 需要提供 plugin_id" }
                val rec = store.findRecord(pluginId)
                    ?: throw ToolPreconditionException("PLUGIN2_NOT_FOUND", "未安装插件或 Mini App：$pluginId")
                val arr = JSONArray()
                manager.permissionStore.listStates(rec).forEach { st ->
                    arr.put(
                        JSONObject()
                            .put("capability", st.capability)
                            .put("label", st.label)
                            .put("granted", st.granted)
                            .put("requires_explicit_consent", st.requiresExplicitConsent),
                    )
                }
                JSONObject()
                    .put("ok", true)
                    .put("plugin_id", pluginId)
                    .put("app_type", rec.manifest.appType)
                    .put("permissions", arr)
                    .toString(2)
            }

            "export" -> {
                require(pluginId.isNotEmpty()) { "export 需要提供 plugin_id" }
                val rec = store.findRecord(pluginId)
                    ?: throw ToolPreconditionException("PLUGIN2_NOT_FOUND", "未安装插件或 Mini App：$pluginId")
                val exportDir = File(store.rootDir, "exports").apply { check(isDirectory || mkdirs()) }
                val safeName = Plugin2Development.safeFolderName(pluginId)
                val outFile = File(exportDir, "$safeName-v${rec.version}-${UUID.randomUUID()}.nexusapp")
                val dataJson = manager.storageEngine.exportDataJson(pluginId)
                StoragePressure.beforeWrite(exportDir)
                val staging = File.createTempFile(".plugin-export-", ".partial", exportDir)
                var moved = false
                val bytes: Long
                val artifactId: String
                try {
                    bytes = staging.outputStream().use { out ->
                        val checkedOutput = object : java.io.FilterOutputStream(out) {
                            override fun write(value: Int) {
                                checkActive()
                                out.write(value)
                            }
                            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                                checkActive()
                                out.write(buffer, offset, length)
                            }
                        }
                        NexusAppPackager.exportToZip(rec, checkedOutput, includeDataJson = dataJson)
                    }
                    currentCoroutineContext().ensureActive()
                    checkActive()
                    Files.move(staging.toPath(), outFile.toPath())
                    moved = true
                    artifactId = CustomExportArtifacts.record(context, outFile.absolutePath, outFile.name,
                        "plugin-export", "device", "application/zip", outFile.length())
                } catch (failure: Throwable) {
                    if (moved) outFile.delete()
                    throw failure
                } finally {
                    staging.delete()
                }
                val published = try {
                    val archiveSettings = GeneratedFilesArchiveSettingsStore.read(context)
                    if (archiveSettings.enabled && archiveSettings.configured && archiveSettings.syncPluginExports) {
                        GeneratedFilesArchive.publishCustomFile(
                            context = context,
                            category = "plugin_export",
                            subFolder = safeName,
                            fileName = outFile.name,
                            expectedBytes = outFile.length(),
                        ) { outFile.inputStream() }?.also { CustomExportArtifacts.markExported(context, artifactId) }
                    } else null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    io.github.mangi.nexo.core.AndroidAgentLogger.warn(
                        "Plugin export archive failed: type=${failure.javaClass.simpleName}",
                    )
                    null
                }
                JSONObject()
                    .put("ok", true)
                    .put("plugin_id", pluginId)
                    .put("version", rec.version)
                    .put("package_path", outFile.absolutePath)
                    .put("artifact_id", artifactId)
                    .put("bytes", bytes)
                    .put("secrets_excluded", true)
                    .apply {
                        if (published != null) {
                            put("visible_path", published.relativePath)
                            put("visible_uri", published.uri)
                        }
                    }
                    .toString(2)
            }

            "logs" -> {
                require(pluginId.isNotEmpty()) { "logs 需要提供 plugin_id" }
                val exists = store.findRecord(pluginId) != null || File(store.devRoot, Plugin2Development.safeFolderName(pluginId)).isDirectory
                if (!exists) {
                    return JSONObject().put("ok", false).put("code", "PLUGIN2_NOT_FOUND")
                        .put("message", "未安装或未找到插件：$pluginId").toString()
                }
                val entries = manager.logsFor(pluginId)
                val arr = JSONArray()
                entries.forEach {
                    arr.put(JSONObject().put("ts", it.timestamp).put("level", it.level).put("message", it.message))
                }
                JSONObject().put("ok", true).put("plugin_id", pluginId).put("logs", arr).toString(2)
            }

            "open" -> {
                require(pluginId.isNotEmpty()) { "open 需要提供 plugin_id" }
                openPage(context, pluginId, args.optString("page_path").trim()).toString(2)
            }

            "inspect" -> inspectPage(context, args).content

            else -> JSONObject().put("ok", false).put("code", "INVALID_ARGUMENT").put("message", "不支持的 plugin action：$action").toString()
        }
    }
}
