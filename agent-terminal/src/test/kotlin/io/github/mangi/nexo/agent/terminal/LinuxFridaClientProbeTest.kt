package io.github.mangi.nexo.agent.terminal

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxFridaClientProbeTest {
    @Test fun checksOnlySupportedDebianAbis() {
        assertTrue(LinuxFridaClientProbe.supports(LinuxDistribution.DEBIAN, listOf("arm64-v8a")))
        assertTrue(LinuxFridaClientProbe.supports(LinuxDistribution.DEBIAN, listOf("x86_64")))
        assertFalse(LinuxFridaClientProbe.supports(LinuxDistribution.DEBIAN, listOf("armeabi-v7a", "x86")))
    }

    @Test fun chrootRunsTheVersionProbeAsAnUnprivilegedGuestUser() {
        val chroot = linuxFridaClientProbeScript(LinuxExecutionBackend.CHROOT)
        assertTrue(chroot.startsWith("exec /usr/sbin/runuser -u nobody -- /bin/sh -c "))
        val proot = linuxFridaClientProbeScript(LinuxExecutionBackend.PROOT)
        assertTrue(proot.contains("GNU_LIBC_VERSION"))
        assertTrue(proot.contains("command -v frida"))
        assertTrue(proot.contains("--version"))
        assertFalse(proot.contains("runuser"))
    }
    @Test fun installerUsesOnlyTheArchitectureWheelAndDoesNotNeedGuestNetworkOrEnsurepip() {
        val arm = LinuxFridaClientProbe.artifacts("arm64-v8a")
        val x64 = LinuxFridaClientProbe.artifacts("x86_64")
        assertTrue(arm.single { it.id == "frida" }.fileName.endsWith("_aarch64.whl"))
        assertTrue(x64.single { it.id == "frida" }.fileName.endsWith("_x86_64.whl"))
        assertTrue(LinuxFridaClientProbe.artifacts("x86").isEmpty())
        assertTrue(arm.all { it.url.startsWith("https://files.pythonhosted.org/") && it.sizeBytes > 0 && it.sha256.length == 64 })
        val script = LinuxFridaClientProbe.installScript("/fixture", arm)
        assertTrue(script.contains("--require-hashes"))
        assertTrue(script.contains("--only-binary=:all:"))
        assertTrue(script.contains("--no-index"))
        assertTrue(script.contains("/usr/bin/python3 -m venv --without-pip"))
        assertFalse(script.contains("frida-server"))
    }
}
