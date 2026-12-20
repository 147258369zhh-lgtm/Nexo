package io.github.mangi.nexo.agent.terminal

import android.content.Context
import io.github.mangi.nexo.agent.network.NexoNetworkProxyProvider
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.file.Files
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RemoteDevBindScope(val bindAddress: String) {
    LOOPBACK("127.0.0.1"),
    LAN("0.0.0.0"),
}

data class RemoteDevSshState(
    val running: Boolean = false,
    val daemonId: String? = null,
    val port: Int = NexoRemoteDevService.DEFAULT_SSH_PORT,
    val username: String = NexoRemoteDevService.DEFAULT_SSH_USER,
    val host: String = NexoRemoteDevPortMonitor.LOOPBACK_HOST,
    val bindScope: RemoteDevBindScope = RemoteDevBindScope.LAN,
    val sshCommand: String = "",
    val vscodeSnippet: String = "",
    val authorizedKeysCount: Int = 0,
    val sshPackageMissing: Boolean = false,
    val lastError: String? = null,
)

data class RemoteDevWebDavState(
    val running: Boolean = false,
    val daemonId: String? = null,
    val port: Int = NexoRemoteDevService.DEFAULT_WEBDAV_PORT,
    val host: String = NexoRemoteDevPortMonitor.LOOPBACK_HOST,
    val bindScope: RemoteDevBindScope = RemoteDevBindScope.LAN,
    val url: String = "",
    val username: String = NexoRemoteDevService.DEFAULT_WEBDAV_USER,
    val ephemeralPassword: String? = null,
    val autoStopAtMs: Long? = null,
    val lastError: String? = null,
) {
    fun credentialsClipboardText(): String =
        "URL: $url\nUser: $username\nPass: ${ephemeralPassword.orEmpty()}"
}

data class RemoteDevSnapshot(
    val ssh: RemoteDevSshState = RemoteDevSshState(),
    val webDav: RemoteDevWebDavState = RemoteDevWebDavState(),
    val mdns: MdnsRegistrationSnapshot = MdnsRegistrationSnapshot(),
    val ports: List<RemoteDevPortStatus> = emptyList(),
    val lanAddress: String? = null,
    val busy: Boolean = false,
    val tailscaleIp: String? = null,
    val tailscaleMagicDns: String? = null,
    val tailscaleSshCommand: String? = null,
    val tailscaleWebDavUrl: String? = null,
)

/** Daemon launch/list/stop seam decoupling [NexoRemoteDevService] from live shell execution in tests. */
internal interface RemoteDevDaemonBackend {
    fun startUbuntuDaemon(command: String, description: String): DaemonStartResult
    fun stopDaemon(id: String): Boolean
    fun listDaemons(): List<DetachedTaskStatus>
}

internal class SupervisorRemoteDevDaemonBackend(context: Context) : RemoteDevDaemonBackend {
    private val appContext = context.applicationContext

    private fun supervisor(): DetachedTaskSupervisor {
        val backend = LinuxEnvironmentSettingsRepository.backend(appContext, LinuxDistribution.UBUNTU)
        val rootfs = LinuxEnvironmentPaths.rootfsDir(appContext, LinuxDistribution.UBUNTU, backend).absolutePath
        val workspace = TerminalPrivateStorage.workspace(appContext.filesDir).absolutePath
        return DetachedTaskSupervisor(
            logger = AndroidAgentLogger,
            recordsFile = DetachedTaskSupervisor.defaultRecordsFile(appContext),
            linuxRootfsPath = rootfs,
            linuxSharedMountsProvider = { SharedFolderMounts.current() },
            workspacePath = workspace,
            linuxBackend = backend,
        )
    }

    override fun startUbuntuDaemon(command: String, description: String): DaemonStartResult {
        val backend = LinuxEnvironmentSettingsRepository.backend(appContext, LinuxDistribution.UBUNTU)
        val identity = TerminalRuntime.defaultIdentity(TerminalEnvironment.UBUNTU, backend = backend)
        return supervisor().start(command, TerminalRuntime.LINUX_WORKSPACE_PATH, identity, TerminalEnvironment.UBUNTU, description = description)
    }

    override fun stopDaemon(id: String): Boolean = supervisor().stop(id)
    override fun listDaemons(): List<DetachedTaskStatus> = supervisor().list()
}

/**
 * Turnkey Remote Dev coordinator:
 * - Rootless `sshd` (8022, key-only, never root password auth) + VS Code snippet + SSH `nexo` CLI env
 * - One-tap `/workspace` WebDAV (8088) with ephemeral Basic Auth & auto-stop lifecycle
 * - mDNS (`_ssh._tcp.` / `_nexo._tcp.`) + honest loopback/LAN active port monitor
 */
class NexoRemoteDevService internal constructor(
    private val workspaceDirProvider: () -> File,
    private val daemonBackend: RemoteDevDaemonBackend,
    private val mdnsAdvertiser: NexoMdnsServiceAdvertiser,
    private val portMonitor: NexoRemoteDevPortMonitor = NexoRemoteDevPortMonitor(),
    private val lanAddressProvider: () -> String? = ::detectLanIpv4Address,
    private val tokenGenerator: (Int) -> String = ::generateSecureToken,
    private val clock: () -> Long = System::currentTimeMillis,
    private val scheduler: ScheduledExecutorService = defaultScheduler(),
    private val sshdInstalledProvider: () -> Boolean = { true },
    private val cliEnvProvider: () -> Map<String, String> = { emptyMap() },
    private val adbLeaseProvider: () -> AutoCloseable? = { null },
) {
    private val lock = Any()
    private var sshAdbLease: AutoCloseable? = null
    private val mutableState = MutableStateFlow(RemoteDevSnapshot())
    val state: StateFlow<RemoteDevSnapshot> = mutableState.asStateFlow()

    private var webDavAutoStopTask: ScheduledFuture<*>? = null
    private var lastSshState = RemoteDevSshState()
    private var lastWebDavState = RemoteDevWebDavState()

    fun refresh(): RemoteDevSnapshot = synchronized(lock) {
        val lanIp = lanAddressProvider()
        val displayHost = lanIp ?: NexoRemoteDevPortMonitor.LOOPBACK_HOST
        val daemons = runCatching { daemonBackend.listDaemons() }.getOrDefault(emptyList())
        val sshDaemon = daemons.firstOrNull { it.running && it.task.description == SSH_DAEMON_DESCRIPTION }
        val webDavDaemon = daemons.firstOrNull { it.running && it.task.description == WEBDAV_DAEMON_DESCRIPTION }
        val sshHost = if (lastSshState.bindScope == RemoteDevBindScope.LOOPBACK) NexoRemoteDevPortMonitor.LOOPBACK_HOST else displayHost

        val sshdReady = runCatching { sshdInstalledProvider() }.getOrDefault(true)
        if (sshDaemon != null) {
            if (sshAdbLease == null) sshAdbLease = adbLeaseProvider()
            writeSshCliEnvFileLocked()
            NexoNetworkProxyProvider.registerInboundForward(TAILSCALE_FORWARD_SSH, lastSshState.port, lastSshState.port)
        } else {
            sshAdbLease?.close()
            sshAdbLease = null
            NexoNetworkProxyProvider.unregisterInboundForward(TAILSCALE_FORWARD_SSH)
        }
        val clearedError = if (sshdReady && lastSshState.lastError == SSH_MISSING_PACKAGE_ERROR) {
            null
        } else {
            lastSshState.lastError
        }
        lastSshState = lastSshState.copy(
            running = sshDaemon != null,
            daemonId = sshDaemon?.task?.id,
            host = sshHost,
            authorizedKeysCount = countAuthorizedKeys(),
            sshPackageMissing = !sshdReady,
            lastError = clearedError,
            sshCommand = buildSshCommand(sshHost, lastSshState.port, lastSshState.username),
            vscodeSnippet = buildVsCodeSnippet(sshHost, lastSshState.port, lastSshState.username),
        )
        if (webDavDaemon == null && lastWebDavState.running) {
            cancelWebDavAutoStopLocked()
            cleanupWebDavAuthFile()
            NexoNetworkProxyProvider.unregisterInboundForward(TAILSCALE_FORWARD_WEBDAV)
            lastWebDavState = lastWebDavState.copy(running = false, daemonId = null, ephemeralPassword = null, autoStopAtMs = null)
        } else if (webDavDaemon != null) {
            val wdHost = if (lastWebDavState.bindScope == RemoteDevBindScope.LOOPBACK) NexoRemoteDevPortMonitor.LOOPBACK_HOST else displayHost
            NexoNetworkProxyProvider.registerInboundForward(TAILSCALE_FORWARD_WEBDAV, lastWebDavState.port, lastWebDavState.port)
            lastWebDavState = lastWebDavState.copy(running = true, daemonId = webDavDaemon.task.id, host = wdHost, url = buildWebDavUrl(wdHost, lastWebDavState.port))
        }
        val ports = portMonitor.probeAll(displayHost = displayHost, extraPorts = NexoRemoteDevPortMonitor.extractPortsFromDaemons(daemons))
        publishLocked(lanIp, ports)
    }

    fun startSsh(
        port: Int = DEFAULT_SSH_PORT,
        bindScope: RemoteDevBindScope = RemoteDevBindScope.LAN,
        username: String = DEFAULT_SSH_USER,
    ): RemoteDevSnapshot = synchronized(lock) {
        require(port in 1024..65535) { "SSH port must be in 1024..65535" }
        val cleanUser = username.trim().ifEmpty { DEFAULT_SSH_USER }
        val lanIp = lanAddressProvider()
        val displayHost = if (bindScope == RemoteDevBindScope.LOOPBACK) NexoRemoteDevPortMonitor.LOOPBACK_HOST else (lanIp ?: NexoRemoteDevPortMonitor.LOOPBACK_HOST)

        val sshdReady = runCatching { sshdInstalledProvider() }.getOrDefault(false)
        if (!sshdReady) {
            lastSshState = lastSshState.copy(
                running = false,
                daemonId = null,
                port = port,
                username = cleanUser,
                host = displayHost,
                bindScope = bindScope,
                authorizedKeysCount = countAuthorizedKeys(),
                sshPackageMissing = true,
                lastError = SSH_MISSING_PACKAGE_ERROR,
            )
            return@synchronized publishLocked(lanIp, portMonitor.probeAll(lanIp ?: NexoRemoteDevPortMonitor.LOOPBACK_HOST))
        }

        val sshDir = File(workspaceDirProvider(), "$REMOTE_DEV_DIR_NAME/ssh").apply { mkdirs(); restrictOwnerOnly(this) }
        val authKeysFile = File(sshDir, "authorized_keys")
        if (!authKeysFile.exists()) {
            authKeysFile.writeText("# Nexo Remote Dev authorized SSH public keys\n", Charsets.UTF_8)
            restrictOwnerOnly(authKeysFile)
        }
        // Clean up any legacy unused pairing_token file.
        runCatching { File(sshDir, "pairing_token").takeIf(File::exists)?.delete() }
        if (sshAdbLease == null) sshAdbLease = adbLeaseProvider()
        writeSshCliEnvFileLocked()

        stopExistingDaemonByDescriptionLocked(SSH_DAEMON_DESCRIPTION)
        when (val result = daemonBackend.startUbuntuDaemon(buildRootlessSshCommand(port, bindScope.bindAddress), SSH_DAEMON_DESCRIPTION)) {
            is DaemonStartResult.Started -> {
                mdnsAdvertiser.advertiseSsh(port)
                mdnsAdvertiser.advertiseWorkspace(if (lastWebDavState.running) lastWebDavState.port else port, lastWebDavState.running, port)
                NexoNetworkProxyProvider.registerInboundForward(TAILSCALE_FORWARD_SSH, port, port)
                lastSshState = RemoteDevSshState(
                    running = true,
                    daemonId = result.task.id,
                    port = port,
                    username = cleanUser,
                    host = displayHost,
                    bindScope = bindScope,
                    sshCommand = buildSshCommand(displayHost, port, cleanUser),
                    vscodeSnippet = buildVsCodeSnippet(displayHost, port, cleanUser),
                    authorizedKeysCount = countAuthorizedKeys(),
                    sshPackageMissing = false,
                    lastError = null,
                )
            }
            is DaemonStartResult.Failed -> {
                val stillRunning = runCatching {
                    daemonBackend.listDaemons().any { it.running && it.task.description == SSH_DAEMON_DESCRIPTION }
                }.getOrDefault(true)
                if (!stillRunning) {
                    sshAdbLease?.close()
                    sshAdbLease = null
                    cleanupSshCliEnvFile()
                }
                lastSshState = lastSshState.copy(
                    running = false,
                    daemonId = null,
                    sshPackageMissing = false,
                    lastError = result.message.ifBlank { result.code },
                )
            }
        }
        publishLocked(lanIp, portMonitor.probeAll(lanIp ?: NexoRemoteDevPortMonitor.LOOPBACK_HOST))
    }

    fun stopSsh(): RemoteDevSnapshot = synchronized(lock) {
        lastSshState.daemonId?.let { runCatching { daemonBackend.stopDaemon(it) } }
        stopExistingDaemonByDescriptionLocked(SSH_DAEMON_DESCRIPTION)
        val stillRunning = runCatching {
            daemonBackend.listDaemons().any { it.running && it.task.description == SSH_DAEMON_DESCRIPTION }
        }.getOrDefault(true)
        if (!stillRunning) {
            cleanupSshCliEnvFile()
            sshAdbLease?.close()
            sshAdbLease = null
        }
        NexoNetworkProxyProvider.unregisterInboundForward(TAILSCALE_FORWARD_SSH)
        mdnsAdvertiser.stopService(NexoMdnsServiceAdvertiser.KEY_SSH)
        if (!lastWebDavState.running) mdnsAdvertiser.stopService(NexoMdnsServiceAdvertiser.KEY_WORKSPACE)
        else mdnsAdvertiser.advertiseWorkspace(lastWebDavState.port, webDavActive = true, sshPort = null)
        lastSshState = lastSshState.copy(running = false, daemonId = null, lastError = null)
        val lanIp = lanAddressProvider()
        publishLocked(lanIp, portMonitor.probeAll(lanIp ?: NexoRemoteDevPortMonitor.LOOPBACK_HOST))
    }

    fun startWebDav(
        port: Int = DEFAULT_WEBDAV_PORT,
        bindScope: RemoteDevBindScope = RemoteDevBindScope.LAN,
        autoStopMs: Long = DEFAULT_WEBDAV_AUTO_STOP_MS,
    ): RemoteDevSnapshot = synchronized(lock) {
        require(port in 1024..65535) { "WebDAV port must be in 1024..65535" }
        val boundedAutoStopMs = autoStopMs.coerceIn(MIN_WEBDAV_AUTO_STOP_MS, MAX_WEBDAV_AUTO_STOP_MS)
        val lanIp = lanAddressProvider()
        val displayHost = if (bindScope == RemoteDevBindScope.LOOPBACK) NexoRemoteDevPortMonitor.LOOPBACK_HOST else (lanIp ?: NexoRemoteDevPortMonitor.LOOPBACK_HOST)
        val password = tokenGenerator(24)

        val webDavDir = File(workspaceDirProvider(), "$REMOTE_DEV_DIR_NAME/webdav").apply { mkdirs(); restrictOwnerOnly(this) }
        File(webDavDir, "auth.env").apply {
            writeText("NEXO_DAV_USER=$DEFAULT_WEBDAV_USER\nNEXO_DAV_PASS=$password\n", Charsets.UTF_8)
            restrictOwnerOnly(this)
        }
        File(webDavDir, "nexo_webdav.py").apply {
            writeText(EMBEDDED_PYTHON_WEBDAV_SERVER, Charsets.UTF_8)
            restrictOwnerOnly(this)
        }

        stopExistingDaemonByDescriptionLocked(WEBDAV_DAEMON_DESCRIPTION)
        cancelWebDavAutoStopLocked()
        when (val result = daemonBackend.startUbuntuDaemon(buildWebDavLaunchCommand(port, bindScope.bindAddress), WEBDAV_DAEMON_DESCRIPTION)) {
            is DaemonStartResult.Started -> {
                mdnsAdvertiser.advertiseWorkspace(port, webDavActive = true, sshPort = lastSshState.port.takeIf { lastSshState.running })
                NexoNetworkProxyProvider.registerInboundForward(TAILSCALE_FORWARD_WEBDAV, port, port)
                lastWebDavState = RemoteDevWebDavState(
                    running = true, daemonId = result.task.id, port = port, host = displayHost, bindScope = bindScope,
                    url = buildWebDavUrl(displayHost, port), username = DEFAULT_WEBDAV_USER,
                    ephemeralPassword = password, autoStopAtMs = clock() + boundedAutoStopMs, lastError = null,
                )
                webDavAutoStopTask = runCatching {
                    scheduler.schedule({ runCatching { stopWebDav() } }, boundedAutoStopMs, TimeUnit.MILLISECONDS)
                }.getOrNull()
            }
            is DaemonStartResult.Failed -> {
                cleanupWebDavAuthFile()
                lastWebDavState = lastWebDavState.copy(running = false, daemonId = null, ephemeralPassword = null, autoStopAtMs = null, lastError = result.message.ifBlank { result.code })
            }
        }
        publishLocked(lanIp, portMonitor.probeAll(lanIp ?: NexoRemoteDevPortMonitor.LOOPBACK_HOST))
    }

    fun stopWebDav(): RemoteDevSnapshot = synchronized(lock) {
        cancelWebDavAutoStopLocked()
        lastWebDavState.daemonId?.let { runCatching { daemonBackend.stopDaemon(it) } }
        stopExistingDaemonByDescriptionLocked(WEBDAV_DAEMON_DESCRIPTION)
        cleanupWebDavAuthFile()
        NexoNetworkProxyProvider.unregisterInboundForward(TAILSCALE_FORWARD_WEBDAV)
        if (!lastSshState.running) mdnsAdvertiser.stopService(NexoMdnsServiceAdvertiser.KEY_WORKSPACE)
        else mdnsAdvertiser.advertiseWorkspace(lastSshState.port, webDavActive = false, sshPort = lastSshState.port)
        lastWebDavState = lastWebDavState.copy(running = false, daemonId = null, ephemeralPassword = null, autoStopAtMs = null, lastError = null)
        val lanIp = lanAddressProvider()
        publishLocked(lanIp, portMonitor.probeAll(lanIp ?: NexoRemoteDevPortMonitor.LOOPBACK_HOST))
    }

    fun stopAll(): RemoteDevSnapshot { stopSsh(); stopWebDav(); mdnsAdvertiser.stopAll(); return refresh() }

    /** Validates and appends an SSH public key to `<workspace>/.nexo_remote_dev/ssh/authorized_keys`. */
    fun addAuthorizedKey(publicKey: String): Boolean = synchronized(lock) {
        val trimmed = publicKey.trim()
        if (!SSH_PUBLIC_KEY_PATTERN.matches(trimmed)) return@synchronized false
        val sshDir = File(workspaceDirProvider(), "$REMOTE_DEV_DIR_NAME/ssh").apply { mkdirs(); restrictOwnerOnly(this) }
        val file = File(sshDir, "authorized_keys")
        val existing = if (file.isFile) file.readLines(Charsets.UTF_8).map(String::trim) else emptyList()
        if (trimmed !in existing) {
            file.writeText((existing.filter(String::isNotEmpty) + trimmed).joinToString("\n") + "\n", Charsets.UTF_8)
            restrictOwnerOnly(file)
        }
        lastSshState = lastSshState.copy(authorizedKeysCount = countAuthorizedKeys())
        mutableState.value = mutableState.value.copy(ssh = lastSshState)
        true
    }

    /** Returns all valid authorized SSH public keys currently configured. */
    fun listAuthorizedKeys(): List<String> = synchronized(lock) {
        val file = File(workspaceDirProvider(), "$REMOTE_DEV_DIR_NAME/ssh/authorized_keys")
        if (!file.isFile) return@synchronized emptyList()
        runCatching {
            file.readLines(Charsets.UTF_8)
                .map(String::trim)
                .filter { it.isNotEmpty() && !it.startsWith("#") && SSH_PUBLIC_KEY_PATTERN.matches(it) }
        }.getOrDefault(emptyList())
    }

    /** Clears all authorized SSH public keys while keeping the file with 0600 permissions. */
    fun clearAuthorizedKeys(): Int = synchronized(lock) {
        val count = countAuthorizedKeys()
        val sshDir = File(workspaceDirProvider(), "$REMOTE_DEV_DIR_NAME/ssh").apply { mkdirs(); restrictOwnerOnly(this) }
        val file = File(sshDir, "authorized_keys")
        file.writeText("# Nexo Remote Dev authorized SSH public keys\n", Charsets.UTF_8)
        restrictOwnerOnly(file)
        lastSshState = lastSshState.copy(authorizedKeysCount = 0)
        mutableState.value = mutableState.value.copy(ssh = lastSshState)
        count
    }

    private fun writeSshCliEnvFileLocked() {
        val safeEnv = ShellProcessSupervisor.filterSafeExtraEnv(runCatching { cliEnvProvider() }.getOrDefault(emptyMap()))
            .filterKeys { it in SSH_CLI_ENV_KEYS }
        if (safeEnv.isEmpty()) return
        val sshDir = File(workspaceDirProvider(), "$REMOTE_DEV_DIR_NAME/ssh").apply { mkdirs(); restrictOwnerOnly(this) }
        val envFile = File(sshDir, SSH_ENV_FILE_NAME)
        val content = buildString {
            appendLine("# Nexo CLI & OpenAI proxy environment (auto-managed, 0600)")
            safeEnv.toSortedMap().forEach { (k, v) ->
                append("export ").append(k).append('=').append(shellQuote(v)).append('\n')
            }
        }
        runCatching {
            envFile.writeText(content, Charsets.UTF_8)
            restrictOwnerOnly(envFile)
        }
    }

    private fun cleanupSshCliEnvFile() {
        runCatching { File(workspaceDirProvider(), "$REMOTE_DEV_DIR_NAME/ssh/$SSH_ENV_FILE_NAME").delete() }
    }

    private fun countAuthorizedKeys(): Int = listAuthorizedKeys().size

    private fun stopExistingDaemonByDescriptionLocked(description: String) {
        runCatching { daemonBackend.listDaemons() }.getOrDefault(emptyList())
            .filter { it.running && it.task.description == description }
            .forEach { runCatching { daemonBackend.stopDaemon(it.task.id) } }
    }

    private fun cancelWebDavAutoStopLocked() { webDavAutoStopTask?.cancel(false); webDavAutoStopTask = null }
    private fun cleanupWebDavAuthFile() { runCatching { File(workspaceDirProvider(), "$REMOTE_DEV_DIR_NAME/webdav/auth.env").delete() } }

    private fun publishLocked(lanIp: String?, ports: List<RemoteDevPortStatus>): RemoteDevSnapshot {
        val tsIp = NexoNetworkProxyProvider.currentTailnetIp()
        val tsDns = NexoNetworkProxyProvider.currentMagicDnsName()
        val tsHost = tsDns ?: tsIp
        return RemoteDevSnapshot(
            ssh = lastSshState,
            webDav = lastWebDavState,
            mdns = mdnsAdvertiser.state.value,
            ports = ports,
            lanAddress = lanIp,
            busy = false,
            tailscaleIp = tsIp,
            tailscaleMagicDns = tsDns,
            tailscaleSshCommand = if (lastSshState.running && tsHost != null) buildSshCommand(tsHost, lastSshState.port, lastSshState.username) else null,
            tailscaleWebDavUrl = if (lastWebDavState.running && tsHost != null) buildWebDavUrl(tsHost, lastWebDavState.port) else null,
        ).also { mutableState.value = it }
    }

    private fun restrictOwnerOnly(file: File) {
        runCatching { file.setReadable(false, false); file.setWritable(false, false); file.setReadable(true, true); file.setWritable(true, true) }
    }

    companion object {
        internal const val DEFAULT_SSH_PORT = 8022
        internal const val DEFAULT_WEBDAV_PORT = 8088
        internal const val DEFAULT_SSH_USER = "root"
        internal const val DEFAULT_WEBDAV_USER = "nexo"
        internal const val REMOTE_DEV_DIR_NAME = ".nexo_remote_dev"
        internal const val SSH_DAEMON_DESCRIPTION = "nexo-remote-dev:ssh"
        internal const val WEBDAV_DAEMON_DESCRIPTION = "nexo-remote-dev:webdav"
        internal const val TAILSCALE_FORWARD_SSH = "remote-dev-ssh"
        internal const val TAILSCALE_FORWARD_WEBDAV = "remote-dev-webdav"
        internal const val SSH_MISSING_PACKAGE_ERROR = "未安装 openssh-server"
        internal const val SSH_ENV_FILE_NAME = "ssh_env"
        internal const val DEFAULT_WEBDAV_AUTO_STOP_MS = 2L * 60L * 60L * 1000L
        internal const val MIN_WEBDAV_AUTO_STOP_MS = 60_000L
        internal const val MAX_WEBDAV_AUTO_STOP_MS = 12L * 60L * 60L * 1000L

        private val SSH_CLI_ENV_KEYS = setOf(
            "NEXO_CLI_URL",
            "NEXO_CLI_TOKEN",
            "NEXO_OPENAI_BASE_URL",
            "NEXO_OPENAI_API_KEY",
        )

        private val SSH_PUBLIC_KEY_PATTERN = Regex(
            """^(?:ssh-ed25519|ssh-rsa|ecdsa-sha2-nistp(?:256|384|521)|sk-ssh-ed25519@openssh\.com)\s+[A-Za-z0-9+/=]{16,}(?:\s+[^\r\n]{1,128})?$""",
        )

        @Volatile private var instance: NexoRemoteDevService? = null

        internal fun isSshdInstalledInRootfs(rootfsDir: File?): Boolean {
            if (rootfsDir == null || !rootfsDir.isDirectory) return false
            return listOf("usr/sbin/sshd", "sbin/sshd").any { rel ->
                val candidate = File(rootfsDir, rel)
                candidate.isFile || Files.isSymbolicLink(candidate.toPath())
            }
        }

        fun get(context: Context): NexoRemoteDevService {
            val app = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: NexoRemoteDevService(
                    workspaceDirProvider = { TerminalPrivateStorage.workspace(app.filesDir) },
                    daemonBackend = SupervisorRemoteDevDaemonBackend(app),
                    mdnsAdvertiser = NexoMdnsServiceAdvertiser(app),
                    sshdInstalledProvider = {
                        val backend = LinuxEnvironmentSettingsRepository.backend(app, LinuxDistribution.UBUNTU)
                        val rootfs = LinuxEnvironmentPaths.rootfsDir(app, LinuxDistribution.UBUNTU, backend)
                        isSshdInstalledInRootfs(rootfs)
                    },
                    cliEnvProvider = { TerminalRuntime.host?.defaultCliBridgeEnv().orEmpty() },
                    adbLeaseProvider = { NexoLocalAdbBridgeServer.acquireForContext(app) },
                ).also { instance = it }
            }
        }

        internal fun buildSshCommand(host: String, port: Int = DEFAULT_SSH_PORT, username: String = DEFAULT_SSH_USER): String =
            "ssh -p $port $username@$host"

        internal fun buildVsCodeSnippet(host: String, port: Int = DEFAULT_SSH_PORT, username: String = DEFAULT_SSH_USER, hostAlias: String = "nexo-phone"): String =
            "Host $hostAlias\n    HostName $host\n    Port $port\n    User $username\n    ForwardAgent no\n    ServerAliveInterval 30"

        internal fun buildWebDavUrl(host: String, port: Int = DEFAULT_WEBDAV_PORT): String = "http://$host:$port/"

        /** Builds a POSIX `/bin/sh` rootless `sshd` launch command (key-only, never root password auth). */
        internal fun buildRootlessSshCommand(port: Int = DEFAULT_SSH_PORT, bindAddress: String = "0.0.0.0"): String {
            val safeBind = if (bindAddress == "127.0.0.1") "127.0.0.1" else "0.0.0.0"
            val dir = "/workspace/$REMOTE_DEV_DIR_NAME/ssh"
            val sshEnvPath = "$dir/$SSH_ENV_FILE_NAME"
            return """
                set -eu
                SSHD_BIN="${'$'}(command -v sshd || echo /usr/sbin/sshd)"
                [ -x "${'$'}SSHD_BIN" ] || { echo "openssh-server not installed" >&2; exit 127; }
                mkdir -p /run/sshd 2>/dev/null || true
                chmod 755 /run/sshd 2>/dev/null || true
                mkdir -p ${shellQuote(dir)} ${shellQuote("$dir/run")}
                chmod 700 ${shellQuote(dir)}
                [ -f ${shellQuote("$dir/ssh_host_ed25519_key")} ] || ssh-keygen -q -t ed25519 -N '' -f ${shellQuote("$dir/ssh_host_ed25519_key")}
                [ -f ${shellQuote("$dir/authorized_keys")} ] || touch ${shellQuote("$dir/authorized_keys")}
                chmod 600 ${shellQuote("$dir/authorized_keys")}
                [ -f ${shellQuote(sshEnvPath)} ] && chmod 600 ${shellQuote(sshEnvPath)} || true
                NEXO_SSH_ENV_LINE='[ -r $sshEnvPath ] && . $sshEnvPath'
                if [ -d /etc/profile.d ]; then
                  printf '#!/bin/sh\n%s\n' "${'$'}NEXO_SSH_ENV_LINE" > /etc/profile.d/nexo_cli.sh 2>/dev/null || true
                fi
                for nexo_rc in /root/.profile /root/.bashrc; do
                  if [ ! -f "${'$'}nexo_rc" ] || ! grep -Fq 'ssh/$SSH_ENV_FILE_NAME' "${'$'}nexo_rc" 2>/dev/null; then
                    printf '\n%s\n' "${'$'}NEXO_SSH_ENV_LINE" >> "${'$'}nexo_rc" 2>/dev/null || true
                  fi
                done
                cat > ${shellQuote("$dir/sshd_config")} <<'NEXO_SSHD_CFG'
                Port $port
                ListenAddress $safeBind
                HostKey $dir/ssh_host_ed25519_key
                AuthorizedKeysFile $dir/authorized_keys
                PidFile $dir/sshd.pid
                PasswordAuthentication no
                KbdInteractiveAuthentication no
                ChallengeResponseAuthentication no
                PermitEmptyPasswords no
                PubkeyAuthentication yes
                PermitRootLogin prohibit-password
                UsePAM no
                StrictModes no
                AllowTcpForwarding yes
                Subsystem sftp internal-sftp
                NEXO_SSHD_CFG
                exec "${'$'}SSHD_BIN" -D -e -f ${shellQuote("$dir/sshd_config")}
            """.trimIndent()
        }

        /** Builds a POSIX `/bin/sh` `/workspace` WebDAV server launcher (rclone -> wsgidav -> python3 fallback). */
        internal fun buildWebDavLaunchCommand(port: Int = DEFAULT_WEBDAV_PORT, bindAddress: String = "0.0.0.0"): String {
            val safeBind = if (bindAddress == "127.0.0.1") "127.0.0.1" else "0.0.0.0"
            val dir = "/workspace/$REMOTE_DEV_DIR_NAME/webdav"
            return """
                set -eu
                AUTH_FILE=${shellQuote("$dir/auth.env")}
                [ -f "${'$'}AUTH_FILE" ] || { echo "missing WebDAV auth file" >&2; exit 1; }
                . "${'$'}AUTH_FILE"
                export NEXO_DAV_USER NEXO_DAV_PASS
                if command -v rclone >/dev/null 2>&1; then
                  exec rclone serve webdav /workspace --addr ${shellQuote("$safeBind:$port")} --user "${'$'}NEXO_DAV_USER" --pass "${'$'}NEXO_DAV_PASS"
                fi
                if command -v wsgidav >/dev/null 2>&1; then
                  exec python3 -c "import os; from wsgidav.wsgidav_app import WsgiDAVApp; from cheroot import wsgi; u=os.environ['NEXO_DAV_USER']; p=os.environ['NEXO_DAV_PASS']; app=WsgiDAVApp({'host':'$safeBind','port':$port,'provider_mapping':{'/':'/workspace'},'simple_dc':{'user_mapping':{'*':{u:{'password':p}}}}}); wsgi.Server(('$safeBind',$port),app).start()"
                fi
                exec python3 ${shellQuote("$dir/nexo_webdav.py")} --host ${shellQuote(safeBind)} --port $port --root /workspace
            """.trimIndent()
        }

        internal fun generateSecureToken(byteLength: Int): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(byteLength.coerceIn(12, 48)).also(SecureRandom()::nextBytes))

        internal fun detectLanIpv4Address(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().asSequence()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList().asSequence() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }?.hostAddress
        }.getOrNull()

        private fun defaultScheduler(): ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "nexo-remote-dev-lifecycle").apply { isDaemon = true } }

        /** Stdlib-only Python 3 WebDAV server for `/workspace` with constant-time Basic Auth and path confinement. */
        internal val EMBEDDED_PYTHON_WEBDAV_SERVER: String = """
            import argparse, base64, hmac, http.server, os, shutil, urllib.parse
            import xml.etree.ElementTree as ET

            class NexoWebDavHandler(http.server.BaseHTTPRequestHandler):
                protocol_version = "HTTP/1.1"
                root_dir, auth_user, auth_pass = "/workspace", "", ""

                def _auth_ok(self):
                    hdr = self.headers.get("Authorization", "")
                    if not hdr.startswith("Basic "): return False
                    try: user, pwd = base64.b64decode(hdr[6:].strip()).decode("utf-8").split(":", 1)
                    except Exception: return False
                    return hmac.compare_digest(user, self.auth_user) and hmac.compare_digest(pwd, self.auth_pass)

                def _require_auth(self):
                    if self._auth_ok(): return True
                    self._empty(401, {"WWW-Authenticate": 'Basic realm="Nexo Workspace"'})
                    return False

                def _resolve(self, raw_path):
                    rel = urllib.parse.unquote(raw_path.split("?", 1)[0]).lstrip("/")
                    base = os.path.realpath(self.root_dir)
                    target = os.path.realpath(os.path.join(base, rel))
                    return target if (target == base or target.startswith(base + os.sep)) else None

                def _empty(self, code, headers=None):
                    self.send_response(code)
                    for k, v in (headers or {}).items(): self.send_header(k, v)
                    self.send_header("Content-Length", "0"); self.end_headers()

                def do_OPTIONS(self):
                    if self._require_auth(): self._empty(200, {"DAV": "1, 2", "Allow": "OPTIONS, GET, HEAD, PUT, DELETE, MKCOL, MOVE, PROPFIND"})

                def do_HEAD(self): self._serve(False)
                def do_GET(self): self._serve(True)

                def _serve(self, send_body):
                    if not self._require_auth(): return
                    target = self._resolve(self.path)
                    if not target: return self._empty(403)
                    if os.path.isdir(target):
                        body = ("\n".join(sorted(os.listdir(target))) + "\n").encode("utf-8")
                        self.send_response(200); self.send_header("Content-Type", "text/plain; charset=utf-8"); self.send_header("Content-Length", str(len(body))); self.end_headers()
                        if send_body: self.wfile.write(body)
                        return
                    if not os.path.isfile(target): return self._empty(404)
                    self.send_response(200); self.send_header("Content-Type", "application/octet-stream"); self.send_header("Content-Length", str(os.path.getsize(target))); self.end_headers()
                    if send_body:
                        with open(target, "rb") as f: shutil.copyfileobj(f, self.wfile)

                def do_PUT(self):
                    if not self._require_auth(): return
                    target = self._resolve(self.path)
                    if not target or os.path.isdir(target): return self._empty(403)
                    rem = int(self.headers.get("Content-Length", "0") or "0")
                    os.makedirs(os.path.dirname(target), exist_ok=True)
                    existed = os.path.exists(target)
                    with open(target, "wb") as f:
                        while rem > 0:
                            chunk = self.rfile.read(min(65536, rem))
                            if not chunk: break
                            f.write(chunk); rem -= len(chunk)
                    self._empty(204 if existed else 201)

                def do_MKCOL(self):
                    if not self._require_auth(): return
                    target = self._resolve(self.path)
                    if not target: return self._empty(403)
                    if os.path.exists(target): return self._empty(405)
                    os.makedirs(target, exist_ok=True); self._empty(201)

                def do_DELETE(self):
                    if not self._require_auth(): return
                    target = self._resolve(self.path)
                    if not target or target == os.path.realpath(self.root_dir): return self._empty(403)
                    if not os.path.exists(target): return self._empty(404)
                    shutil.rmtree(target) if os.path.isdir(target) else os.remove(target)
                    self._empty(204)

                def do_MOVE(self):
                    if not self._require_auth(): return
                    src = self._resolve(self.path)
                    dst = self._resolve(urllib.parse.urlparse(self.headers.get("Destination", "")).path)
                    if not src or not dst or not os.path.exists(src): return self._empty(400)
                    os.makedirs(os.path.dirname(dst), exist_ok=True); shutil.move(src, dst); self._empty(201)

                def do_PROPFIND(self):
                    if not self._require_auth(): return
                    target = self._resolve(self.path)
                    if not target: return self._empty(403)
                    if not os.path.exists(target): return self._empty(404)
                    items = [(self.path.split("?", 1)[0] or "/", target)]
                    if os.path.isdir(target) and self.headers.get("Depth", "1") != "0":
                        base = items[0][0].rstrip("/")
                        for name in sorted(os.listdir(target)):
                            child = os.path.join(target, name)
                            items.append((base + "/" + urllib.parse.quote(name) + ("/" if os.path.isdir(child) else ""), child))
                    ms = ET.Element("{DAV:}multistatus")
                    for href, fs_path in items:
                        resp = ET.SubElement(ms, "{DAV:}response"); ET.SubElement(resp, "{DAV:}href").text = href
                        ps = ET.SubElement(resp, "{DAV:}propstat"); prop = ET.SubElement(ps, "{DAV:}prop")
                        ET.SubElement(prop, "{DAV:}displayname").text = os.path.basename(fs_path) or "workspace"
                        rt = ET.SubElement(prop, "{DAV:}resourcetype")
                        if os.path.isdir(fs_path): ET.SubElement(rt, "{DAV:}collection")
                        else: ET.SubElement(prop, "{DAV:}getcontentlength").text = str(os.path.getsize(fs_path))
                        ET.SubElement(ps, "{DAV:}status").text = "HTTP/1.1 200 OK"
                    body = b'<?xml version="1.0" encoding="utf-8"?>' + ET.tostring(ms, encoding="utf-8")
                    self.send_response(207); self.send_header("Content-Type", "application/xml; charset=utf-8"); self.send_header("Content-Length", str(len(body))); self.end_headers()
                    self.wfile.write(body)

                def log_message(self, fmt, *args): pass

            def main():
                ap = argparse.ArgumentParser()
                ap.add_argument("--host", default="0.0.0.0"); ap.add_argument("--port", type=int, default=8088); ap.add_argument("--root", default="/workspace")
                args = ap.parse_args()
                NexoWebDavHandler.root_dir, NexoWebDavHandler.auth_user, NexoWebDavHandler.auth_pass = args.root, os.environ.get("NEXO_DAV_USER", "nexo"), os.environ.get("NEXO_DAV_PASS", "")
                if not NexoWebDavHandler.auth_pass: raise SystemExit("NEXO_DAV_PASS required")
                http.server.ThreadingHTTPServer((args.host, args.port), NexoWebDavHandler).serve_forever()

            if __name__ == "__main__": main()
        """.trimIndent()
    }
}
