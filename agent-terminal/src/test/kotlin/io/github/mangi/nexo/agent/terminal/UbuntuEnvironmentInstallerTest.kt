package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.agent.cli.NexoCliScriptDeployer
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UbuntuEnvironmentInstallerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun verifiedUbuntu24045ArtifactsUseDirectHttpsMirrorsWithoutGhProxy() {
        val arm64 = UbuntuEnvironmentInstaller.artifactForAbis(listOf("armeabi-v7a", "arm64-v8a", "x86_64"))
        requireNotNull(arm64)
        assertEquals("24.04.5", arm64.version)
        assertEquals("ubuntu-base-24.04.5-base-arm64.tar.gz", arm64.fileName)
        assertEquals(29_936_675L, arm64.sizeBytes)
        assertEquals("a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2", arm64.sha256)
        assertEquals("https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz", arm64.url)
        assertTrue(arm64.preferredUrls.any { it.startsWith("https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/") })
        assertTrue(arm64.preferredUrls.any { it.startsWith("https://mirrors.ustc.edu.cn/ubuntu-cdimage/") })
        assertTrue(arm64.preferredUrls.any { it.startsWith("https://mirrors.aliyun.com/ubuntu-cdimage/") })
        assertTrue(arm64.preferredUrls.none { "gh-proxy" in it })

        val amd64 = UbuntuEnvironmentInstaller.artifactForAbis(listOf("x86_64"))
        requireNotNull(amd64)
        assertEquals("ubuntu-base-24.04.5-base-amd64.tar.gz", amd64.fileName)
        assertEquals(30_028_293L, amd64.sizeBytes)
        assertEquals("e77b6f10c2590cef872b33ee9f635a0e3fd1f57fb074c0e52b5c7f56147a0c86", amd64.sha256)

        assertNull(UbuntuEnvironmentInstaller.artifactForAbis(listOf("armeabi-v7a", "x86")))
    }

    @Test
    fun deb822SourcesEnableAllFourComponentsAndOfficialKeyring() {
        val arm64Sources = UbuntuEnvironmentInstaller.deb822SourcesText("https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports")
        assertTrue(arm64Sources.contains("Types: deb"))
        assertTrue(arm64Sources.contains("URIs: https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports"))
        assertTrue(arm64Sources.contains("Suites: noble noble-updates noble-backports noble-security"))
        assertTrue(arm64Sources.contains("Components: main restricted universe multiverse"))
        assertTrue(arm64Sources.contains("Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg"))
    }

    @Test
    fun defaultLocaleUvGlobalVenvPypiAndNpmMirrorsArePreconfigured() {
        val profile = UbuntuEnvironmentInstaller.nexoEnvProfileScript()
        assertTrue(profile.contains("export LANG=C.UTF-8"))
        assertTrue(profile.contains("export LC_ALL=C.UTF-8"))
        assertTrue(profile.contains("export VIRTUAL_ENV=/opt/nexo/venv"))
        assertTrue(profile.contains("/opt/nexo/venv/bin"))
        assertTrue(profile.contains("https://pypi.tuna.tsinghua.edu.cn/simple"))
        assertTrue(profile.contains("https://registry.npmmirror.com"))

        val envFile = UbuntuEnvironmentInstaller.etcEnvironmentText()
        assertTrue(envFile.contains("LANG=C.UTF-8"))
        assertTrue(envFile.contains("LC_ALL=C.UTF-8"))
        assertTrue(envFile.contains("VIRTUAL_ENV=/opt/nexo/venv"))

        assertTrue(UbuntuEnvironmentInstaller.pipConfText().contains("index-url = https://pypi.tuna.tsinghua.edu.cn/simple"))
        assertTrue(UbuntuEnvironmentInstaller.uvTomlText().contains("https://pypi.tuna.tsinghua.edu.cn/simple"))
        assertTrue(UbuntuEnvironmentInstaller.npmrcText().contains("registry=https://registry.npmmirror.com"))

        val venvScript = UbuntuEnvironmentInstaller.uvGlobalVenvBootstrapScript(listOf("https://mirror.example.com/python"))
        assertTrue(venvScript.contains("uv python install --default"))
        assertTrue(venvScript.contains("uv venv --allow-existing --seed /opt/nexo/venv"))
    }

    @Test
    fun buildEssentialIsOnDemandNotInPythonOrNodeOrBasePackages() {
        assertFalse("build-essential" in UbuntuEnvironmentInstaller.AGENT_PACKAGES)
        assertTrue(UbuntuEnvironmentInstaller.AGENT_PACKAGES.containsAll(listOf("git", "curl", "jq", "ripgrep", "fd-find", "sqlite3", "ca-certificates", "libatomic1")))
        assertFalse("build-essential" in LinuxPackageProfiles.PYTHON.spec(LinuxDistribution.UBUNTU).packages)
        assertFalse("build-essential" in LinuxPackageProfiles.NODE.spec(LinuxDistribution.UBUNTU).packages)
        assertTrue("build-essential" in LinuxCapabilityCatalog.C_CPP.spec(LinuxDistribution.UBUNTU).packages)
        assertEquals(LinuxCapabilityCatalog.C_CPP, LinuxCapabilityCatalog.BUILD_ESSENTIAL)
    }

    @Test
    fun versionReaderPrefersOsReleaseOverDebianVersion() {
        val rootfs = temporaryFolder.newFolder("ubuntu-ver")
        File(rootfs, "etc").mkdirs()
        File(rootfs, "etc/debian_version").writeText("trixie/sid\n")
        File(rootfs, "etc/os-release").writeText(
            """
            NAME="Ubuntu"
            VERSION_ID="24.04"
            PRETTY_NAME="Ubuntu 24.04.5 LTS"
            """.trimIndent(),
        )
        assertEquals("24.04.5", UbuntuEnvironmentInstaller.readInstalledVersion(rootfs))

        File(rootfs, "etc/os-release").writeText("NAME=\"Ubuntu\"\nVERSION_ID=\"24.04\"\n")
        assertEquals("24.04", UbuntuEnvironmentInstaller.readInstalledVersion(rootfs))
    }

    @Test
    fun automaticCliRefreshSkipsMissingCustomAndCurrentScripts() {
        val root = temporaryFolder.newFolder("cli-rootfs")
        val target = File(root, "usr/local/bin/nexo")
        assertFalse(NexoCliScriptDeployer.upgradeBundledScript(root))
        assertFalse(target.exists())
        target.parentFile!!.mkdirs()
        val custom = "#!/bin/sh\n# nexo-cli-version=5\necho custom\n".padEnd(12_987)
        target.writeText(custom)
        assertFalse(NexoCliScriptDeployer.upgradeBundledScript(root))
        assertEquals(custom, target.readText())
        target.writeText(NexoCliScriptDeployer.renderPosixScript())
        assertTrue(NexoCliScriptDeployer.isUpToDate(root))
        assertFalse(NexoCliScriptDeployer.upgradeBundledScript(root))
    }

    @Test
    fun nexoAptAndNexoCliScriptsUseUtf8AndPassPosixShSyntaxCheck() {
        val aptScript = UbuntuEnvironmentInstaller.aptMirrorScript()
        assertTrue(aptScript.contains("LANG=C.UTF-8 LC_ALL=C.UTF-8"))
        assertTrue(aptScript.contains("Components: main restricted universe multiverse"))
        assertTrue(aptScript.contains("nexo-ubuntu.sources"))
        assertTrue(aptScript.contains("nexo_apt_bootstrap_ca"))
        assertTrue(aptScript.contains("dist-upgrade --no-remove -y"))
        assertFalse(aptScript.contains("LC_ALL=C "))

        val cliScript = NexoCliScriptDeployer.renderPosixScript()
        assertTrue(cliScript.startsWith("#!/bin/sh\n"))
        assertTrue(cliScript.contains("NEXO_CLI_URL"))
        assertTrue(cliScript.contains("NEXO_CLI_TOKEN"))
        assertTrue(cliScript.contains("X-Nexo-Exit-Code"))
        assertTrue(cliScript.contains("namespace == \"notify\" and tok.strip().lower() == \"list\""))
        assertTrue(cliScript.contains("notify::list)"))

        val sh = runCatching { ProcessBuilder("sh", "-c", "exit 0").start().waitFor() == 0 }.getOrDefault(false)
        if (sh) {
            listOf("nexo-apt" to aptScript, "nexo" to cliScript).forEach { (name, body) ->
                val proc = ProcessBuilder("sh", "-n").redirectErrorStream(true).start()
                proc.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val stderr = proc.inputStream.bufferedReader().use { it.readText() }
                assertEquals("POSIX sh -n failed for $name:\n$stderr", 0, proc.waitFor())
            }
        }
    }

    @Test
    fun sharedRootfsOwnershipScriptUsesRecursiveChmodRootHome0755AndSelinuxMcsChcon() {
        val filesDir = temporaryFolder.newFolder("files")
        val rootfs = File(filesDir, "terminal-user/ubuntu/rootfs").apply { mkdirs() }
        val script = UbuntuEnvironmentInstaller.sharedRootfsOwnershipScript(rootfs, filesDir, "10549:10549")

        assertTrue("BusyBox branch must use recursive chmod -R a+rX", script.contains("chmod -R a+rX"))
        assertFalse("Must not use non-recursive BusyBox chmod a+rX", script.contains("\" chmod a+rX "))
        assertTrue("Must normalize /root to 0755 for PRoot", script.contains("chmod 0755"))
        assertTrue("Must preserve symlinks with chown -h", script.contains("chown -h 10549:10549"))
        assertTrue("Must read parent filesDir SELinux context via system toybox/stat (not BusyBox stat)", script.contains("/system/bin/toybox stat -c %C"))
        assertTrue("Must validate 4-part SELinux context before chcon", script.contains("*:*:*:*"))
        assertTrue("Must apply chcon -hR to preserve symlink MCS labels", script.contains("chcon -hR"))
        assertTrue("Must include restorecon -RF fallback", script.contains("restorecon -RF"))

        val sh = runCatching { ProcessBuilder("sh", "-c", "exit 0").start().waitFor() == 0 }.getOrDefault(false)
        if (sh) {
            val proc = ProcessBuilder("sh", "-n").redirectErrorStream(true).start()
            proc.outputStream.use { it.write(script.toByteArray(Charsets.UTF_8)) }
            val stderr = proc.inputStream.bufferedReader().use { it.readText() }
            assertEquals("POSIX sh -n failed for sharedRootfsOwnershipScript:\n$stderr", 0, proc.waitFor())
        }
    }

    @Test
    fun hardlinkFallbackRecoversWhenLinkSyscallIsDeniedAndDeleteTreeNoFollowRemovesNestedFiles() {
        val dir = temporaryFolder.newFolder("hardlink-fallback")
        val src = File(dir, "usr/bin/perl").apply {
            parentFile!!.mkdirs()
            writeText("#!/bin/sh\necho ok\n")
            setExecutable(true, true)
        }
        val target = File(dir, "usr/bin/perl5.38.2")

        RootlessLinuxInstaller.createHardlinkOrFallback(target, src) { _, _ ->
            throw java.nio.file.AccessDeniedException("link(2) blocked by SELinux")
        }

        assertTrue(target.exists())
        assertEquals(src.readText(), target.readText())

        assertTrue(RootlessLinuxInstaller.deleteTreeNoFollow(dir))
        assertFalse(dir.exists())
    }

    @Test
    fun aptScriptConfiguresJavaToolOptionsCacheStartAndUvFallback() {
        val aptScript = UbuntuEnvironmentInstaller.aptMirrorScript()
        assertTrue(aptScript.contains("JAVA_TOOL_OPTIONS"))
        assertTrue(aptScript.contains("APT::Cache-Start=100000000"))

        val uvScript = UbuntuEnvironmentInstaller.uvGlobalVenvBootstrapScript()
        assertTrue(uvScript.contains("https://mirror.nju.edu.cn/github-release/astral-sh/python-build-standalone"))
        assertTrue(uvScript.contains("--python /usr/bin/python3"))
    }
}
