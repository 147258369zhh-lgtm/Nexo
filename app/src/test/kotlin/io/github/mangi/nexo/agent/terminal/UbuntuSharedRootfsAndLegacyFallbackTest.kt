package io.github.mangi.nexo.agent.terminal

import android.app.Application
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class UbuntuSharedRootfsAndLegacyFallbackTest {
    @Before
    fun setUp() {
        SettingsDataStore.init(RuntimeEnvironment.getApplication())
    }

    @Test
    fun ubuntuUsesSingleSharedRootfsPathForBothChrootAndProot() {
        val context = RuntimeEnvironment.getApplication()
        val chrootRootfs = LinuxEnvironmentPaths.rootfsDir(context, LinuxDistribution.UBUNTU, LinuxExecutionBackend.CHROOT)
        val prootRootfs = LinuxEnvironmentPaths.rootfsDir(context, LinuxDistribution.UBUNTU, LinuxExecutionBackend.PROOT)

        assertEquals(chrootRootfs.absolutePath, prootRootfs.absolutePath)
        assertTrue(chrootRootfs.invariantSeparatorsPath.endsWith("/terminal-user/ubuntu/rootfs"))
        assertTrue(TerminalPrivateStorage.isSharedUbuntuPath(chrootRootfs.absolutePath))
    }

    @Test
    fun shellProcessSupervisorDispatchesExplicitBackendOnSameSharedRootfs() {
        val context = RuntimeEnvironment.getApplication()
        val sharedRootfs = LinuxEnvironmentPaths.rootfsDir(context, LinuxDistribution.UBUNTU, LinuxExecutionBackend.PROOT)
        val nativeDir = File(context.cacheDir, "fake-native").apply { mkdirs() }
        val supervisor = ShellProcessSupervisor(
            workspacePath = File(context.filesDir, "terminal-user/workspace").absolutePath,
            cliEnvProvider = { mapOf("NEXO_CLI_URL" to "http://127.0.0.1:19999", "NEXO_CLI_TOKEN" to "tok") },
        )

        val prootPayload = supervisor.buildLinuxPayload(
            rootfsPath = sharedRootfs.absolutePath,
            command = "echo ok",
            linuxBackend = LinuxExecutionBackend.PROOT,
            extraEnv = mapOf("NEXO_CLI_URL" to "http://127.0.0.1:19999"),
        )
        val chrootPayload = supervisor.buildLinuxPayload(
            rootfsPath = sharedRootfs.absolutePath,
            command = "echo ok",
            linuxBackend = LinuxExecutionBackend.CHROOT,
            extraEnv = mapOf("NEXO_CLI_URL" to "http://127.0.0.1:19999"),
        )

        assertTrue("PROOT dispatch should use proot or NEXO_PROOT_UNAVAILABLE", "proot" in prootPayload.lowercase())
        assertFalse("PROOT payload must not invoke chroot", "chroot " in prootPayload)
        assertTrue("CHROOT dispatch should use unshare + chroot", "unshare -m" in chrootPayload && "chroot" in chrootPayload)
        assertTrue("CHROOT payload should inject C.UTF-8 & global venv", "LANG=C.UTF-8" in chrootPayload && "/opt/nexo/venv/bin" in chrootPayload)
        assertTrue("CHROOT payload should pass extraEnv", "NEXO_CLI_URL=http://127.0.0.1:19999" in chrootPayload)

        val directProot = ProotCommandBuilder.payload(
            rootfsPath = "/data/user/0/io.github.zhh_lgtm.nexo/files/terminal-user/ubuntu/rootfs",
            command = "echo ok",
            nativeDirectory = nativeDir,
            workspace = "/data/user/0/io.github.zhh_lgtm.nexo/files/terminal-user/workspace",
            inputsWorkspace = "/data/user/0/io.github.zhh_lgtm.nexo/files/terminal-user/workspace",
            tempDirectory = File(context.cacheDir, "proot-tmp").apply { mkdirs() },
            publicStorageGranted = false,
            extraEnv = mapOf("NEXO_CLI_TOKEN" to "secret-tok"),
        )
        assertTrue(directProot.contains("libproot_exec.so"))
        assertTrue(directProot.contains("VIRTUAL_ENV=/opt/nexo/venv"))
        assertFalse("Credentials must never enter argv", directProot.contains("secret-tok"))
        assertTrue(directProot.contains("IFS= read -r NEXO_CLI_TOKEN"))
        assertTrue(directProot.contains("export NEXO_CLI_TOKEN"))
        assertTrue(directProot.contains("exec 3<&0"))
    }

    @Suppress("DEPRECATION")
    @Test
    fun legacyDebianDataStoreSourcesAndInstallerShimMigrateCleanlyToUbuntu() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val beforeDist = SettingsDataStore.linuxDistributionFlow().first()
        val sourcesFile = File(context.filesDir, "linux-environment/sources.json")
        val ubuntuRootfs = LinuxEnvironmentPaths.sharedUbuntuRootfsDir(context)
        val legacyDebianRootfs = File(context.filesDir, "terminal/debian/rootfs")
        try {
            // 1. DataStore legacy "debian" migrates to UBUNTU.
            SettingsDataStore.setLinuxDistribution("debian")
            assertEquals(LinuxDistribution.UBUNTU, LinuxEnvironmentSettingsRepository.selectedFlow(context).first())
            assertEquals(LinuxDistribution.UBUNTU, LinuxEnvironmentSettingsRepository.executionSelection(context).distribution)

            // 2. sources.json legacy "DEBIAN" custom source migrates to UBUNTU.
            sourcesFile.parentFile?.mkdirs()
            sourcesFile.writeText(
                """{"version":2,"sources":[{"id":"source-old","name":"OldMirror","distribution":"DEBIAN","kind":"apt","archiveUrl":"https://mirror.example.com/ubuntu-ports"}]}""",
            )
            val entries = LinuxSourceSettings.entries(context)
            assertEquals(1, entries.size)
            assertEquals(LinuxDistribution.UBUNTU, entries.single().distribution)

            // 3. Legacy rootfs remains intact while all execution targets Ubuntu.
            ubuntuRootfs.deleteRecursively()
            legacyDebianRootfs.mkdirs()
            File(legacyDebianRootfs, LinuxEnvironmentPaths.READY_MARKER).writeText("version=13\n")
            assertEquals(
                ubuntuRootfs.absolutePath,
                LinuxEnvironmentPaths.rootfsDir(context, LinuxDistribution.DEBIAN, LinuxExecutionBackend.CHROOT).absolutePath,
            )
            assertTrue(File(legacyDebianRootfs, LinuxEnvironmentPaths.READY_MARKER).isFile)

            ubuntuRootfs.mkdirs()
            File(ubuntuRootfs, LinuxEnvironmentPaths.READY_MARKER).writeText("version=24.04.5\n")
            File(ubuntuRootfs, "etc").mkdirs()
            File(ubuntuRootfs, "etc/os-release").writeText("PRETTY_NAME=\"Ubuntu 24.04.5 LTS\"\nVERSION_ID=\"24.04\"\n")
            File(ubuntuRootfs, LinuxEnvironmentPaths.COMMON_TOOLS_MARKER).writeText(
                "toolset=${LinuxEnvironmentPaths.TOOLSET_REVISION}\nubuntu_toolset=${LinuxEnvironmentPaths.UBUNTU_TOOLSET_REVISION}\n",
            )
            assertEquals(
                ubuntuRootfs.absolutePath,
                LinuxEnvironmentPaths.rootfsDir(context, LinuxDistribution.DEBIAN, LinuxExecutionBackend.CHROOT).absolutePath,
            )
            val shimStatus = DebianEnvironmentInstaller(context, backend = LinuxExecutionBackend.PROOT).status()
            assertEquals(DebianEnvironmentState.READY, shimStatus.state)
            assertEquals("24.04.5", shimStatus.version)
        } finally {
            ubuntuRootfs.deleteRecursively()
            legacyDebianRootfs.deleteRecursively()
            sourcesFile.delete()
            SettingsDataStore.setLinuxDistribution(beforeDist)
            LinuxEnvironmentSettingsRepository.initialize(context)
        }
    }

    @Test
    fun rootWorkspaceUnifiesWithPrivateUserWorkspaceAndRootDeviceDefaultsToChrootOnSharedRootfs() {
        val context = RuntimeEnvironment.getApplication()
        TerminalRuntime.initialize(context)
        val expectedWorkspace = TerminalPrivateStorage.workspace(context.filesDir).absolutePath

        assertEquals(expectedWorkspace, TerminalRuntime.workspace("user"))
        assertEquals(expectedWorkspace, TerminalRuntime.workspace("root"))
        assertFalse(TerminalRuntime.workspace("root").startsWith("/data/local/tmp/nexo"))

        // Root device with shared Ubuntu rootfs ready (both chrootReady & prootReady true) defaults to CHROOT.
        assertEquals(
            LinuxExecutionBackend.CHROOT,
            LinuxEnvironmentSettingsRepository.resolveBackend(rootAvailable = true),
        )
        // Non-Root device with shared Ubuntu rootfs ready defaults to PROOT.
        assertEquals(
            LinuxExecutionBackend.PROOT,
            LinuxEnvironmentSettingsRepository.resolveBackend(rootAvailable = false),
        )
    }

    @Test
    fun chrootRoMountsSelinuxFixupAndProotRoGuardExecuteOnAnyHost() {
        val fixed = mutableListOf<String>()
        val supervisor = ShellProcessSupervisor(
            rootAvailable = { true },
            workspacePath = "/data/user/0/io.github.zhh_lgtm.nexo/files/terminal-user/workspace",
            workspaceFixupRunner = { ws, _ -> fixed += ws },
        )
        val chrootPayload = supervisor.buildLinuxPayload(
            rootfsPath = "/data/user/0/io.github.zhh_lgtm.nexo/files/terminal-user/ubuntu/rootfs",
            command = "echo ok",
            linuxBackend = LinuxExecutionBackend.CHROOT,
            extraReadOnlyMounts = mapOf(
                "/data/user/0/io.github.zhh_lgtm.nexo/cache/plugin" to "/nexo-plugin/code",
                "/tmp/evil" to "/../escape",
            ),
        )
        assertTrue(chrootPayload.contains("mount -o remount,ro,bind"))
        assertTrue(chrootPayload.contains("nexo_mount_ro_optional"))
        assertFalse(chrootPayload.contains("/../escape"))
        assertTrue(chrootPayload.contains("chown -h"))
        assertTrue(chrootPayload.contains("stat -c %C"))
        assertTrue(chrootPayload.contains("chcon -hR"))
        assertTrue(chrootPayload.contains("restorecon -RF"))

        supervisor.fixupWorkspaceOwnership(rootLifetime = null)
        assertEquals(listOf("/data/user/0/io.github.zhh_lgtm.nexo/files/terminal-user/workspace"), fixed)

        assertFalse(ProotCommandBuilder.SUPPORTS_KERNEL_READ_ONLY_MOUNTS)
        assertTrue(ProotCommandBuilder.isValidExtraReadOnlyMount("/data/local/plugin", "/nexo-plugin/code", false))
        assertFalse(ProotCommandBuilder.isValidExtraReadOnlyMount("/data/local/plugin", "/workspace/shadow", false))
        assertFalse(ProotCommandBuilder.isValidExtraReadOnlyMount("/sdcard/Download", "/nexo-plugin/dl", false))
        val strictProot = ProotCommandBuilder.payload(
            rootfsPath = "/rootfs",
            command = "echo ok",
            extraReadOnlyMounts = mapOf("/data/local/plugin" to "/nexo-plugin/code"),
            strictReadOnlyMounts = true,
        )
        assertTrue(strictProot.contains("NEXO_PROOT_RO_MOUNT_UNSUPPORTED"))
        assertTrue(strictProot.contains("exit 126"))
    }
}
