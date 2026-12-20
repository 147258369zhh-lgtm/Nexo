package io.github.mangi.nexo.agent.terminal

import java.io.File
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NexoRemoteDevServiceTest {
    @Test
    fun startUserDaemonAcceptsAndPersistsDescriptionParameter() {
        val method = DetachedTaskSupervisor::class.java.declaredMethods.firstOrNull { it.name == "startUserDaemon" }
        assertNotNull("startUserDaemon must exist on DetachedTaskSupervisor", method)
        val stringParams = method!!.parameterTypes.count { it == String::class.java }
        // id, token, command, cwd, description -> 5 String parameters (environment is TerminalEnvironment)
        assertTrue(
            "startUserDaemon must accept description parameter so PRoot SSH/WebDAV tracking survives refresh",
            stringParams >= 5,
        )

        // Verify DetachedTask JSON persistence preserves description for PRoot user daemons
        val task = DetachedTask(
            id = "dm_proot_01",
            pid = 4242L,
            token = "tok-proot",
            command = "python3 webdav.py",
            cwd = "/workspace",
            identity = "user",
            environment = TerminalEnvironment.UBUNTU,
            logPath = "/workspace/daemon/dm_proot_01.log",
            startedAt = 1_700_000_000_000L,
            backend = LinuxExecutionBackend.PROOT,
            hostWorkspace = "/data/user/0/io.github.zhh_lgtm.nexo/files/workspace",
            description = NexoRemoteDevService.WEBDAV_DAEMON_DESCRIPTION,
        )
        val restored = task.toRecordJson().toDetachedTask()
        assertTrue(restored.description == NexoRemoteDevService.WEBDAV_DAEMON_DESCRIPTION)
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeDaemonBackend : RemoteDevDaemonBackend {
        private val seq = AtomicInteger(1)
        val running = LinkedHashMap<String, DetachedTask>()
        val startedCommands = mutableListOf<Pair<String, String>>()
        val stoppedIds = mutableListOf<String>()

        override fun startUbuntuDaemon(command: String, description: String): DaemonStartResult {
            startedCommands += description to command
            val id = "dm_test_${seq.getAndIncrement()}"
            val task = DetachedTask(
                id = id,
                pid = 1000L + seq.get(),
                token = "tok-$id",
                command = command,
                cwd = "/workspace",
                identity = "user",
                environment = TerminalEnvironment.UBUNTU,
                logPath = "/workspace/daemon/$id.log",
                startedAt = 1_700_000_000_000L,
                backend = LinuxExecutionBackend.PROOT,
                description = description,
            )
            running[id] = task
            return DaemonStartResult.Started(task)
        }

        override fun stopDaemon(id: String): Boolean {
            stoppedIds += id
            return running.remove(id) != null
        }

        override fun listDaemons(): List<DetachedTaskStatus> =
            running.values.map { DetachedTaskStatus(it, running = true) }
    }

    private class FakeMdnsBackend(private val failWith: String? = null) : NexoMdnsBackend {
        val registered = LinkedHashMap<String, Triple<String, String, Int>>()
        val unregistered = mutableListOf<String>()

        override fun register(
            serviceName: String,
            serviceType: String,
            port: Int,
            attributes: Map<String, String>,
            onRegistered: (String) -> Unit,
            onFailed: (String) -> Unit,
        ): Any? {
            if (failWith != null) {
                onFailed(failWith)
                return null
            }
            val handle = "$serviceType:$serviceName:$port"
            registered[handle] = Triple(serviceName, serviceType, port)
            onRegistered(serviceName)
            return handle
        }

        override fun unregister(handle: Any) {
            val key = handle as String
            registered.remove(key)
            unregistered += key
        }
    }

    @Test
    fun sshLaunchGeneratesCommandVsCodeSnippetKeyOnlyConfigAndMdnsRecords() {
        val daemons = FakeDaemonBackend()
        val mdnsBackend = FakeMdnsBackend()
        val mdns = NexoMdnsServiceAdvertiser(mdnsBackend)
        val leasesAcquired = AtomicInteger()
        val leasesReleased = AtomicInteger()
        val service = NexoRemoteDevService(
            workspaceDirProvider = { tempFolder.root },
            daemonBackend = daemons,
            mdnsAdvertiser = mdns,
            portMonitor = NexoRemoteDevPortMonitor(tcpProbe = { _, port, _ -> port == 8022 }),
            lanAddressProvider = { "192.168.1.42" },
            tokenGenerator = { "fixedPairToken123" },
            sshdInstalledProvider = { true },
            adbLeaseProvider = {
                leasesAcquired.incrementAndGet()
                AutoCloseable { leasesReleased.incrementAndGet() }
            },
            cliEnvProvider = {
                mapOf(
                    "NEXO_CLI_URL" to "http://127.0.0.1:41234",
                    "NEXO_CLI_TOKEN" to "ssh-cli-token-xyz",
                    "NEXO_OPENAI_BASE_URL" to "http://127.0.0.1:41234/v1",
                    "NEXO_OPENAI_API_KEY" to "ssh-cli-token-xyz",
                )
            },
        )

        val validKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMockKeyPayloadForUnitTest12345 user@laptop"
        assertTrue(service.addAuthorizedKey(validKey))
        assertFalse(service.addAuthorizedKey("not-a-valid-key"))
        assertEquals(listOf(validKey), service.listAuthorizedKeys())

        val started = service.startSsh(port = 8022)
        assertTrue(started.ssh.running)
        assertEquals(1, leasesAcquired.get())
        service.refresh()
        assertEquals(1, leasesAcquired.get())
        assertEquals(0, leasesReleased.get())
        assertFalse(started.ssh.sshPackageMissing)
        assertEquals(8022, started.ssh.port)
        assertEquals("ssh -p 8022 root@192.168.1.42", started.ssh.sshCommand)
        assertTrue(started.ssh.vscodeSnippet.contains("Host nexo-phone"))
        assertTrue(started.ssh.vscodeSnippet.contains("HostName 192.168.1.42"))
        assertTrue(started.ssh.vscodeSnippet.contains("Port 8022"))
        assertEquals(1, started.ssh.authorizedKeysCount)

        // Verify ssh_env persisted with NEXO_CLI_* & NEXO_OPENAI_* exports
        val sshEnvFile = File(tempFolder.root, ".nexo_remote_dev/ssh/${NexoRemoteDevService.SSH_ENV_FILE_NAME}")
        assertTrue("ssh_env must be written on startSsh", sshEnvFile.isFile)
        val envText = sshEnvFile.readText()
        assertTrue(envText.contains("NEXO_CLI_URL="))
        assertTrue(envText.contains("NEXO_CLI_TOKEN="))
        assertTrue(envText.contains("NEXO_OPENAI_BASE_URL="))
        assertTrue(envText.contains("NEXO_OPENAI_API_KEY="))

        // Verify rootless sshd script enforces key-only auth, creates /run/sshd, and sources ssh_env.
        val sshCmd = daemons.startedCommands.single().second
        assertTrue(sshCmd.contains("mkdir -p /run/sshd"))
        assertTrue(sshCmd.contains("ssh_env"))
        assertTrue(sshCmd.contains("PasswordAuthentication no"))
        assertTrue(sshCmd.contains("PermitEmptyPasswords no"))
        assertTrue(sshCmd.contains("PubkeyAuthentication yes"))
        assertTrue(sshCmd.contains("PermitRootLogin prohibit-password"))

        // Verify mDNS advertised both _ssh._tcp. and _nexo._tcp.
        assertEquals(MdnsAdvertiserState.ACTIVE, started.mdns.state)
        assertTrue(started.mdns.services.any { it.serviceType == "_ssh._tcp." && it.port == 8022 })
        assertTrue(started.mdns.services.any { it.serviceType == "_nexo._tcp." })

        // Verify stopSsh tears down daemon, ssh_env, and mDNS cleanly.
        val stopped = service.stopSsh()
        assertFalse(stopped.ssh.running)
        assertEquals(1, leasesReleased.get())
        assertFalse("ssh_env must be cleaned up on stopSsh", sshEnvFile.exists())
        assertEquals(MdnsAdvertiserState.STOPPED, stopped.mdns.state)
        assertTrue(mdnsBackend.registered.isEmpty())

        // Verify clearAuthorizedKeys empties keys cleanly.
        assertEquals(1, service.clearAuthorizedKeys())
        assertTrue(service.listAuthorizedKeys().isEmpty())
    }

    @Test
    fun sshPreflightBlocksStartWhenOpensshServerMissingAndPortMonitorDistinguishesLoopbackVsLan() {
        val fakeRootfs = tempFolder.newFolder("ubuntu-rootfs")
        assertFalse(NexoRemoteDevService.isSshdInstalledInRootfs(fakeRootfs))

        val daemons = FakeDaemonBackend()
        val mdns = NexoMdnsServiceAdvertiser(FakeMdnsBackend())
        val service = NexoRemoteDevService(
            workspaceDirProvider = { tempFolder.root },
            daemonBackend = daemons,
            mdnsAdvertiser = mdns,
            portMonitor = NexoRemoteDevPortMonitor(
                tcpProbe = { host, port, _ ->
                    when (port) {
                        8022 -> true // reachable on both 127.0.0.1 and LAN
                        5173 -> host == "127.0.0.1" // loopback-only
                        else -> false
                    }
                },
            ),
            lanAddressProvider = { "192.168.1.42" },
            sshdInstalledProvider = { NexoRemoteDevService.isSshdInstalledInRootfs(fakeRootfs) },
        )

        val blocked = service.startSsh(port = 8022)
        assertFalse("Must never falsely claim SSH is running when sshd is missing", blocked.ssh.running)
        assertTrue(blocked.ssh.sshPackageMissing)
        assertEquals(NexoRemoteDevService.SSH_MISSING_PACKAGE_ERROR, blocked.ssh.lastError)
        assertTrue("Must not start sshd daemon when binary is missing", daemons.startedCommands.isEmpty())

        // Honest port monitor: 8022 is LAN-reachable, 5173 is loopback-only.
        val sshPort = blocked.ports.first { it.port == 8022 }
        val vitePort = blocked.ports.first { it.port == 5173 }
        assertTrue(sshPort.alive)
        assertTrue(sshPort.lanReachable)
        assertEquals("ssh://192.168.1.42:8022", sshPort.url)
        assertTrue(vitePort.alive)
        assertFalse(vitePort.lanReachable)
        assertEquals("http://127.0.0.1:5173", vitePort.url)

        // Once sshd exists in rootfs, refresh clears sshPackageMissing and startSsh succeeds.
        File(fakeRootfs, "usr/sbin/sshd").apply { parentFile?.mkdirs(); writeText("#!/bin/sh\n") }
        assertTrue(NexoRemoteDevService.isSshdInstalledInRootfs(fakeRootfs))
        val refreshed = service.refresh()
        assertFalse(refreshed.ssh.sshPackageMissing)
        assertNull(refreshed.ssh.lastError)
        val started = service.startSsh(port = 8022)
        assertTrue(started.ssh.running)
    }

    @Test
    fun webDavGeneratesEphemeralAuthWritesPythonFallbackAndCleansUpOnStop() {
        val daemons = FakeDaemonBackend()
        val mdnsBackend = FakeMdnsBackend()
        val service = NexoRemoteDevService(
            workspaceDirProvider = { tempFolder.root },
            daemonBackend = daemons,
            mdnsAdvertiser = NexoMdnsServiceAdvertiser(mdnsBackend),
            portMonitor = NexoRemoteDevPortMonitor(tcpProbe = { _, port, _ -> port == 8088 }),
            lanAddressProvider = { "192.168.1.50" },
            tokenGenerator = { "ephemeralPass999" },
            clock = { 1_700_000_000_000L },
        )

        val started = service.startWebDav(port = 8088, autoStopMs = 120_000L)
        assertTrue(started.webDav.running)
        assertEquals("http://192.168.1.50:8088/", started.webDav.url)
        assertEquals("nexo", started.webDav.username)
        assertEquals("ephemeralPass999", started.webDav.ephemeralPassword)
        assertEquals(1_700_000_120_000L, started.webDav.autoStopAtMs)
        assertTrue(started.webDav.credentialsClipboardText().contains("ephemeralPass999"))

        val authFile = File(tempFolder.root, ".nexo_remote_dev/webdav/auth.env")
        val pyFile = File(tempFolder.root, ".nexo_remote_dev/webdav/nexo_webdav.py")
        assertTrue(authFile.isFile)
        assertTrue(authFile.readText().contains("NEXO_DAV_PASS=ephemeralPass999"))
        assertTrue(pyFile.isFile)
        val pySrc = pyFile.readText()
        assertTrue(pySrc.contains("hmac.compare_digest"))
        assertTrue(pySrc.contains("do_PROPFIND"))
        assertTrue(pySrc.contains("os.path.realpath"))

        val stopped = service.stopWebDav()
        assertFalse(stopped.webDav.running)
        assertNull(stopped.webDav.ephemeralPassword)
        assertFalse("auth.env must be removed on stop", authFile.exists())
        assertEquals(MdnsAdvertiserState.STOPPED, stopped.mdns.state)
    }

    @Test
    fun portMonitorProbesLiveAndClosedLoopbackPortsAndHandlesMdnsUnavailableGracefully() {
        ServerSocket(0).use { liveSocket ->
            val livePort = liveSocket.localPort
            val closedPort = ServerSocket(0).use { it.localPort }

            val monitor = NexoRemoteDevPortMonitor(
                probeTimeoutMs = 150,
                defaultSpecs = listOf(
                    RemoteDevPortSpec(livePort, "Live"),
                    RemoteDevPortSpec(closedPort, "Closed"),
                ),
            )
            val custom = monitor.registerPort(5173, "Vite")
            assertEquals(5173, custom.port)

            val statuses = monitor.probeAll(displayHost = "127.0.0.1")
            val liveStatus = statuses.firstOrNull { it.port == livePort }
            val closedStatus = statuses.firstOrNull { it.port == closedPort }
            assertNotNull(liveStatus)
            assertNotNull(closedStatus)
            assertTrue("Bound loopback ServerSocket must probe alive", liveStatus!!.alive)
            assertEquals("http://127.0.0.1:$livePort", liveStatus.url)
            assertFalse("Closed loopback port must probe not alive", closedStatus!!.alive)
        }

        // Graceful error handling when Android NSD is unavailable.
        val unavailableMdns = NexoMdnsServiceAdvertiser(FakeMdnsBackend(failWith = "NSD_UNAVAILABLE"))
        val snap = unavailableMdns.advertiseSsh(8022)
        assertEquals(MdnsAdvertiserState.UNAVAILABLE, snap.state)
        assertEquals("NSD_UNAVAILABLE", snap.errorMessage)
    }
}
