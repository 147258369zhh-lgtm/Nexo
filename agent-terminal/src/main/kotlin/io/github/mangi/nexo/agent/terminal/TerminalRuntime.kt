package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import android.content.Context
import android.content.SharedPreferences
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.network.GoProcessEnvironment
import java.io.File

interface TerminalHost {
    fun preferences(): SharedPreferences?
    fun acquireUserTask(context: Context, id: String, onStop: () -> Unit): Boolean
    fun releaseUserTask(id: String)
    fun pluginCliBridgeEnv(pluginId: String): Map<String, String>
    fun defaultCliBridgeEnv(): Map<String, String>
    fun defaultDaemonCliBridgeEnv(daemonId: String?): Map<String, String>
    fun adbEnv(context: Context): Map<String, String>
    fun installError(context: Context, code: String): String
}

/** App 进程的终端运行条件；读取能力不会触发 su 授权。 */
object TerminalRuntime {
    const val ROOT_WORKSPACE_PATH = "/data/local/tmp/nexo"
    const val LINUX_WORKSPACE_PATH = WorkspaceLayout.LINUX_WORKSPACE_PATH
    /** 会话输入目录（App 私密工作区）在 Linux 中的固定入口。 */
    const val LINUX_INPUTS_PATH = WorkspaceLayout.LINUX_INPUTS_PATH

    @Volatile private var appContext: Context? = null
    @Volatile internal var host: TerminalHost? = null
        private set

    @Synchronized
    fun bind(value: TerminalHost) {
        check(host == null || host === value)
        host = value
    }

    fun acquireUserTask(id: String, onStop: () -> Unit): Boolean {
        val context = appContext ?: return !ShellProcessSupervisor.isAndroidRuntime()
        return host?.acquireUserTask(context, id, onStop) ?: false
    }

    fun releaseUserTask(id: String) {
        if (appContext != null) host?.releaseUserTask(id)
    }

    fun initialize(context: Context) {
        appContext = context.applicationContext
        File(userWorkspacePath).mkdirs()
        ensureAndroidBinShims(context.applicationContext)
        LinuxOfflinePackageStore.prepareStoreLayout(context.applicationContext)
    }

    val androidBinDir: File? get() = appContext?.let { File(it.filesDir, "terminal-bin") }

    internal fun ensureAndroidBinShims(context: Context): File? {
        val adbExec = File(context.applicationInfo.nativeLibraryDir, "libnexo_adb_exec.so")
            .takeIf { it.isFile } ?: return null
        val binDir = File(context.filesDir, "terminal-bin").apply { mkdirs() }
        val shim = File(binDir, "adb")
        val script = "#!/system/bin/sh\nGOMEMLIMIT=${GoProcessEnvironment.MEMORY_LIMIT} GOGC=${GoProcessEnvironment.GC_PERCENT} exec '${adbExec.absolutePath.replace("'", "'\\''")}' \"\$@\"\n"
        runCatching {
            if (!shim.isFile || shim.readText() != script) {
                shim.writeText(script, Charsets.UTF_8)
            }
            shim.setExecutable(true, false)
        }
        return binDir
    }

    val applicationContextOrNull: Context? get() = appContext

    val packageStorePath: String? get() = appContext?.let { LinuxOfflinePackageStore.storeDir(it).absolutePath }
    val packageStoreOwner: String? get() = appContext?.let { LinuxOfflinePackageStore.appOwnerSpec(it) }

    val rootAvailable: Boolean get() = RootAccess.isGranted
    val publicStorageGranted: Boolean get() = appContext != null &&
        runCatching { android.os.Environment.isExternalStorageManager() }.getOrDefault(false)
    val nativeLibraryDir: File? get() = appContext?.applicationInfo?.nativeLibraryDir?.let(::File)
    val userWorkspacePath: String get() = WorkspaceLayout.workspacePath(appContext?.filesDir)
    val temporaryDirectory: File get() = appContext?.let { File(it.cacheDir, "terminal/proot") }
        ?: File(System.getProperty("java.io.tmpdir"), "nexo-proot")

    fun defaultIdentity(
        environment: TerminalEnvironment,
        rootfsPath: String? = null,
        backend: LinuxExecutionBackend? = null,
    ): String = when {
        environment.isLinux -> {
            val resolved = backend ?: LinuxEnvironmentPaths.backendOf(rootfsPath)
            if (resolved == LinuxExecutionBackend.PROOT) "user" else "root"
        }
        rootAvailable -> "root"
        else -> "user"
    }

    /** Root 与普通身份统一落在 App 私密工作区 `WorkspaceLayout.workspace(filesDir)`，不再分裂到 `/data/local/tmp/nexo`。 */
    fun workspace(identity: String): String = userWorkspacePath

    fun nativeExecutable(name: String): File? = nativeLibraryDir?.let { File(it, name) }
        ?.takeIf { it.isFile && it.canExecute() }
}
