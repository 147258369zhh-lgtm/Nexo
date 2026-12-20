package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.agent.network.GoProcessEnvironment
import java.io.File

/** guest 的 root 只是 UID 映射，宿主进程始终保留 App UID。 */
object ProotCommandBuilder {
    const val DEFAULT_LINUX_PATH: String =
        "/opt/nexo/venv/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    const val DEFAULT_GLOBAL_VENV: String = "/opt/nexo/venv"

    private val SAFE_ENV_KEY = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
    private val FORBIDDEN_GUEST_ENV_KEYS = setOf("LD_PRELOAD", "LD_LIBRARY_PATH", "PROOT_LOADER", "PROOT_TMP_DIR")
    private val RESERVED_GUEST_MOUNT_ROOTS = setOf(
        "/",
        "/proc",
        "/sys",
        "/dev",
        "/workspace",
        TerminalRuntime.LINUX_INPUTS_PATH,
    )

    /** PRoot 在用户态 ptrace 模拟路径绑定，无法由内核强制 `remount,ro,bind`。 */
    const val SUPPORTS_KERNEL_READ_ONLY_MOUNTS: Boolean = false

    fun available(): Boolean = TerminalRuntime.nativeExecutable("libproot_exec.so") != null &&
        TerminalRuntime.nativeExecutable("libproot_loader.so") != null

    fun payload(
        rootfsPath: String,
        command: String?,
        sharedMounts: List<SharedFolderMount> = emptyList(),
        termType: String = "dumb",
        nativeDirectory: File? = TerminalRuntime.nativeLibraryDir,
        workspace: String = TerminalRuntime.userWorkspacePath,
        inputsWorkspace: String = TerminalRuntime.userWorkspacePath,
        tempDirectory: File = TerminalRuntime.temporaryDirectory,
        publicStorageGranted: Boolean = TerminalRuntime.publicStorageGranted,
        pkgStorePath: String? = null,
        extraEnv: Map<String, String> = emptyMap(),
        extraReadOnlyMounts: Map<String, String> = emptyMap(),
        strictReadOnlyMounts: Boolean = false,
        extraWritableMounts: Map<String, String> = emptyMap(),
        isolateFromHostStorage: Boolean = false,
        restrictDirectNetwork: Boolean = false,
    ): String {
        if (strictReadOnlyMounts && extraReadOnlyMounts.isNotEmpty()) {
            return "echo NEXO_PROOT_RO_MOUNT_UNSUPPORTED >&2; exit 126"
        }
        val native = nativeDirectory ?: return "echo NEXO_PROOT_UNAVAILABLE >&2; exit 127"
        val proot = File(native, "libproot_exec.so").absolutePath
        val loader = File(native, "libproot_loader.so").absolutePath
        val initialGuestWorkDir = if (isolateFromHostStorage) "/tmp" else "/workspace"
        val args = mutableListOf(proot, "--root-id", "--link2symlink", "--kill-on-exit", "--sysvipc", "-r", rootfsPath, "-w", initialGuestWorkDir)
        fun bind(source: String, destination: String = source) {
            require(':' !in source && ':' !in destination) { "共享路径不能包含冒号" }
            args += listOf("-b", "$source:$destination")
        }
        listOf("/dev", "/proc", "/sys").filter { File(it).isDirectory }.forEach { bind(it) }
        if (!isolateFromHostStorage) {
            bind(workspace, "/workspace")
            bind(inputsWorkspace, TerminalRuntime.LINUX_INPUTS_PATH)
        }
        if (!pkgStorePath.isNullOrBlank() && ':' !in pkgStorePath && File(pkgStorePath).isDirectory) {
            bind(pkgStorePath, LinuxOfflinePackageStore.GUEST_STORE_PATH)
        }
        if (':' !in tempDirectory.absolutePath) {
            bind(tempDirectory.absolutePath, "/dev/shm")
        }
        val adbBinary = File(native, "libnexo_adb_exec.so")
        if (!isolateFromHostStorage && adbBinary.isFile && ':' !in adbBinary.absolutePath) {
            tempDirectory.mkdirs()
            val adbShim = File(tempDirectory, "nexo-guest-adb")
            val shimScript = "#!/bin/sh\nGOMEMLIMIT=${GoProcessEnvironment.MEMORY_LIMIT} GOGC=${GoProcessEnvironment.GC_PERCENT} exec /usr/local/lib/nexo-adb \"\$@\"\n"
            if (!adbShim.isFile || adbShim.readText() != shimScript) adbShim.writeText(shimScript)
            check(adbShim.setExecutable(true, false)) { "Cannot make guest adb shim executable" }
            bind(adbBinary.absolutePath, "/usr/local/lib/nexo-adb")
            bind(adbShim.absolutePath, "/usr/local/bin/adb")
        }
        if (!isolateFromHostStorage && publicStorageGranted && File("/storage/emulated/0").canRead()) {
            bind("/storage/emulated/0")
        }
        if (!isolateFromHostStorage) {
            SharedFolderMounts.validated(sharedMounts, workspace).filter {
                permittedSharedSource(it.sourcePath, publicStorageGranted) &&
                    File(it.sourcePath).isDirectory && File(it.sourcePath).canRead()
            }.forEach {
                bind(it.sourcePath, "${SharedFolderMounts.LINUX_MOUNTS_ROOT}/${it.name}")
            }
        }
        extraReadOnlyMounts.forEach { (hostPath, guestPath) ->
            if (isValidExtraReadOnlyMount(hostPath, guestPath, publicStorageGranted)) {
                bind(hostPath, guestPath)
            }
        }
        val validWritableMounts = extraWritableMounts.filter { (hostPath, guestPath) ->
            isValidExtraReadOnlyMount(hostPath, guestPath, publicStorageGranted)
        }
        validWritableMounts.forEach { (hostPath, guestPath) ->
            bind(hostPath, guestPath)
        }
        if (restrictDirectNetwork && ':' !in tempDirectory.absolutePath) {
            val isolatedResolv = File(tempDirectory, "nexo-isolated-resolv.conf")
            runCatching {
                tempDirectory.mkdirs()
                isolatedResolv.writeText("# Nexo isolated third-party plugin\nnameserver 127.0.0.1\n", Charsets.UTF_8)
            }
            bind(isolatedResolv.absolutePath, "/etc/resolv.conf")
        }
        args += listOf(
            "/usr/bin/env", "-i",
            "HOME=/root",
            "USER=root",
            "LOGNAME=root",
            "SHELL=/bin/sh",
            "TERM=$termType",
            "LANG=C.UTF-8",
            "LC_ALL=C.UTF-8",
            "TMPDIR=/tmp",
            "VIRTUAL_ENV=$DEFAULT_GLOBAL_VENV",
            "PATH=$DEFAULT_LINUX_PATH",
        )
        if (restrictDirectNetwork) {
            args += "NEXO_NETWORK_ISOLATED=1"
        }
        val bridge = BridgeEnvironment(extraEnv)
        bridge.publicValues.forEach { (key, value) ->
            if (key.matches(SAFE_ENV_KEY) && key !in FORBIDDEN_GUEST_ENV_KEYS && '\u0000' !in value) {
                args += "$key=$value"
            }
        }
        if (command != null) args += "NO_COLOR=1"
        args += bridge.guest()
        args += "/bin/sh"
        if (command != null) args += listOf("-lc", command)
        val hostDirsToPrepare = buildList {
            if (!isolateFromHostStorage) {
                add(workspace)
                add(inputsWorkspace)
            }
            add(tempDirectory.absolutePath)
            validWritableMounts.keys.forEach(::add)
        }.distinct().joinToString(" ", transform = ::shellQuote)
        return "[ -x ${shellQuote(proot)} ] && [ -x ${shellQuote(loader)} ] || { echo NEXO_PROOT_UNAVAILABLE >&2; exit 127; }; " +
            "mkdir -p $hostDirsToPrepare || exit 125; " +
            "export PROOT_LOADER=${shellQuote(loader)} PROOT_TMP_DIR=${shellQuote(tempDirectory.absolutePath)} PROOT_NO_SECCOMP=1; " +
            "unset LD_PRELOAD; " + bridge.wrap(args.joinToString(" ", transform = ::shellQuote))
    }

    fun isValidExtraReadOnlyMount(
        hostPath: String,
        guestPath: String,
        publicStorageGranted: Boolean,
    ): Boolean {
        if (hostPath.isBlank() || !guestPath.startsWith("/")) return false
        if (':' in hostPath || ':' in guestPath) return false
        if (hostPath.any(Char::isISOControl) || guestPath.any(Char::isISOControl)) return false
        val guestSegments = guestPath.split('/').filter { it.isNotEmpty() && it != "." }
        if (guestSegments.isEmpty() || guestSegments.any { it == ".." }) return false
        val normalizedGuest = "/" + guestSegments.joinToString("/")
        if (RESERVED_GUEST_MOUNT_ROOTS.any { normalizedGuest == it || (it != "/" && normalizedGuest.startsWith("$it/")) }) {
            return false
        }
        return permittedSharedSource(hostPath, publicStorageGranted)
    }

    fun permittedSharedSource(path: String, publicStorageGranted: Boolean): Boolean {
        fun isPublicStoragePath(candidate: String): Boolean =
            candidate == "/sdcard" || candidate.startsWith("/sdcard/") ||
                candidate == "/storage" || candidate.startsWith("/storage/") ||
                candidate == "/mnt/media_rw" || candidate.startsWith("/mnt/media_rw/") ||
                candidate.startsWith("/mnt/runtime/") || candidate.startsWith("/mnt/user/")
        val lexical = SharedFolderMounts.normalizeSourcePath(path.replace('\\', '/')).orEmpty()
        val canonical = runCatching { File(path).canonicalPath }.getOrDefault(path)
        return !(isPublicStoragePath(lexical) || isPublicStoragePath(canonical)) || publicStorageGranted
    }
}
