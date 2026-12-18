package io.github.mangi.nexo.agent.terminal

import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.runtime.AgentExecutionService
import java.io.File

internal enum class LinuxExecutionBackend(val wireName: String) {
    CHROOT("chroot"),
    PROOT("proot"),
}

/** App 进程的终端运行条件；读取能力不会触发 su 授权。 */
internal object TerminalRuntime {
    const val ROOT_WORKSPACE_PATH = "/data/local/tmp/nexo"
    const val LINUX_WORKSPACE_PATH = "/workspace"
    /** 会话输入目录（App 私密工作区）在 Linux 中的固定入口。 */
    const val LINUX_INPUTS_PATH = "/nexo-inputs"

    @Volatile private var appContext: Context? = null
    private var backgroundJobs: BackgroundTerminalJobs? = null

    @Synchronized
    fun backgroundJobs(context: Context): BackgroundTerminalJobs {
        val app = context.applicationContext
        return backgroundJobs ?: BackgroundTerminalJobs(
            supervisor = DetachedTaskSupervisor(AndroidAgentLogger, DetachedTaskSupervisor.defaultRecordsFile(app)),
            logger = AndroidAgentLogger,
            acquireLease = { onStop -> AgentExecutionService.acquire(app, "terminal-background-commands", onStop = onStop) },
            releaseLease = { AgentExecutionService.release("terminal-background-commands") },
            onCompleted = { BackgroundCommandNotification.show(app, it) },
            completionNotificationsEnabled = { app.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled() },
        ).also { backgroundJobs = it }
    }

    fun acquireUserTask(id: String, onStop: () -> Unit): Boolean =
        appContext?.let { AgentExecutionService.acquire(it, id, onStop = onStop) } ?: true

    fun releaseUserTask(id: String) {
        if (appContext != null) AgentExecutionService.release(id)
    }

    fun initialize(context: Context) {
        appContext = context.applicationContext
        io.github.mangi.nexo.agent.subagent.SubagentProfileCatalog.defaultAgentsDirProvider = {
            File(userWorkspacePath, "agents")
        }
        File(userWorkspacePath).mkdirs()
        ensureAndroidBinShims(context.applicationContext)
        LinuxOfflinePackageStore.prepareStoreLayout(context.applicationContext)
        NexoArtifactBus.shared.attachPersistenceFile(
            File(context.applicationContext.filesDir, NexoArtifactBus.PERSISTENCE_FILE_NAME),
        )
    }

    val androidBinDir: File? get() = appContext?.let { File(it.filesDir, "terminal-bin") }

    internal fun ensureAndroidBinShims(context: Context): File? {
        val adbExec = File(context.applicationInfo.nativeLibraryDir, "libnexo_adb_exec.so")
            .takeIf { it.isFile } ?: return null
        val binDir = File(context.filesDir, "terminal-bin").apply { mkdirs() }
        val shim = File(binDir, "adb")
        val script = "#!/system/bin/sh\nexec '${adbExec.absolutePath.replace("'", "'\\''")}' \"\$@\"\n"
        runCatching {
            if (!shim.isFile || shim.readText() != script) {
                shim.writeText(script, Charsets.UTF_8)
            }
            shim.setExecutable(true, false)
        }
        return binDir
    }

    internal val applicationContextOrNull: Context? get() = appContext

    val packageStorePath: String? get() = appContext?.let { LinuxOfflinePackageStore.storeDir(it).absolutePath }
    val packageStoreOwner: String? get() = appContext?.let { LinuxOfflinePackageStore.appOwnerSpec(it) }

    val rootAvailable: Boolean get() = RootAccess.isGranted
    val publicStorageGranted: Boolean get() = appContext != null &&
        runCatching { android.os.Environment.isExternalStorageManager() }.getOrDefault(false)
    val nativeLibraryDir: File? get() = appContext?.applicationInfo?.nativeLibraryDir?.let(::File)
    val userWorkspacePath: String get() = appContext?.let {
        TerminalPrivateStorage.workspace(it.filesDir).absolutePath
    } ?: File(System.getProperty("java.io.tmpdir"), "nexo-terminal-workspace").absolutePath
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

    /** Root 与普通身份统一落在 App 私密工作区 `TerminalPrivateStorage.workspace(filesDir)`，不再分裂到 `/data/local/tmp/nexo`。 */
    fun workspace(identity: String): String = userWorkspacePath

    fun nativeExecutable(name: String): File? = nativeLibraryDir?.let { File(it, name) }
        ?.takeIf { it.isFile && it.canExecute() }
}
