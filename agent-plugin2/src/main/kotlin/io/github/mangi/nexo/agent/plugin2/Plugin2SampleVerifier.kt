package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRunner
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

internal class Plugin2SampleVerifier(
    private val appContext: Context,
    private val store: Plugin2Store,
    private val quickJsClient: Plugin2QuickJsClient,
    private val ubuntuBackend: UbuntuPluginSubprocessBackend,
    private val ubuntuRunnerProvider: () -> UbuntuSubprocessRunner,
    private val appendLog: (String, String, String) -> Unit,
) {
    fun verifyPreparedProject(project: GitHubPluginProject, sample: JSONObject?): String {
        require(project.digest.contentEquals(GitHubPluginProject.digest(project.directory))) { "待安装文件已变化" }
        return verifyIsolatedSample(project.directory, project.manifest, sample)
    }

    fun verifyDevelopmentSample(directory: File, manifest: Plugin2Manifest, sample: JSONObject): String =
        verifyIsolatedSample(directory, manifest, sample)

    private fun verifyIsolatedSample(directory: File, manifest: Plugin2Manifest, sample: JSONObject?): String {
        check(!store.isSafeMode() || manifest.runtime == null) { "安全模式已暂停运行插件样例" }
        return verifyGitHubPluginSample(
            directory = directory,
            manifest = manifest,
            sample = sample,
            invoke = { code, handler, args ->
                quickJsClient.invoke(code, handler, args, JSONObject()) { _, _ -> error("样例不提供宿主工具或账号访问") }
            },
            linuxInvoke = { dir, def, handler, args ->
                val runner = ubuntuRunnerProvider()
                val runtime = def.runtime
                if (runtime == null || !ubuntuBackend.supports(runtime.type) || !runner.isAvailable(requireRootless = true)) {
                    null
                } else {
                    val stagingBackend = UbuntuPluginSubprocessBackend(
                        cacheRootProvider = { appContext.cacheDir },
                        dataDirProvider = { File(appContext.cacheDir, "p2-sample-data").apply { mkdirs() } },
                        preferencesProvider = { _, _ -> JSONObject() },
                        runnerProvider = { runner },
                        appendLog = appendLog,
                        defaultRootlessForTrusted = true,
                    )
                    val ephemeralRecord = Plugin2Record(
                        id = def.id,
                        version = def.version,
                        enabled = true,
                        approved = true,
                        sourceKind = "sample",
                        sourcePath = dir.absolutePath,
                        installDir = dir.absolutePath,
                        installedAt = 0L,
                        updatedAt = 0L,
                        manifest = def,
                        trustTier = PluginTrustTier.THIRD_PARTY_IMPORTED,
                    )
                    runBlocking(Dispatchers.IO) {
                        val out = stagingBackend.invoke(
                            Plugin2BackendInvocation(
                                record = ephemeralRecord,
                                runtime = runtime.copy(resident = false),
                                handler = handler,
                                args = args,
                                isolatedExport = true,
                                path = PluginInvocationPath.AGENT_TOOL_OR_CLI,
                            ),
                        ) { _, _ -> error("样例不提供宿主工具或账号访问") }
                        JSONObject().put("ok", true).put("result", out)
                    }
                }
            },
        )
    }
}
