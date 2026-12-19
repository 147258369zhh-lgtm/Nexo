package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.terminal.LinuxExecutionBackend.CHROOT
import io.github.mangi.nexo.agent.terminal.LinuxExecutionBackend.PROOT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Plugin2LinuxLaunchTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun chrootIsUnavailableEvenWithAppRoot() {
        for (granted in listOf(false, true)) {
            val error = assertThrows(Plugin2LinuxUnavailable::class.java) {
                requirePlugin2LinuxBackend(CHROOT, granted, rootfsReady = true, prootAvailable = true)
            }
            assertEquals("PLUGIN2_LINUX_PROOT_REQUIRED", error.code)
            assertTrue(error.message.orEmpty().contains(if (granted) "Root 身份传给插件" else "未确认 Android Root"))
        }
    }

    @Test fun prootRequiresItsOwnRootfsAndLoaderButNoRootGrant() {
        requirePlugin2LinuxBackend(PROOT, false, true, true)
        assertEquals("PLUGIN2_LINUX_ENVIRONMENT_NOT_READY", assertThrows(Plugin2LinuxUnavailable::class.java) {
            requirePlugin2LinuxBackend(PROOT, true, false, true)
        }.code)
        assertEquals("PLUGIN2_LINUX_LAUNCHER_UNAVAILABLE", assertThrows(Plugin2LinuxUnavailable::class.java) {
            requirePlugin2LinuxBackend(PROOT, true, true, false)
        }.code)
    }

    @Test fun defaultAndCustomCommandsUseGuestCodeDirectory() {
        val runtime = Plugin2RuntimeRef("python", "lib/main file.py")
        assertEquals("cd '/nexo-inputs' && exec 'python3' '-u' './lib/main file.py'", plugin2GuestCommand(runtime))
        assertEquals("cd '/nexo-inputs' && exec 'node' 'a;b.js'",
            plugin2GuestCommand(runtime.copy(type = "javascript", command = listOf("node", "a;b.js"))))
    }

    @Test fun guestCodeEditsLeaveInstalledFilesIntact() {
        val installed = temp.newFolder("installed")
        val entry = installed.resolve("lib/main.js").apply { parentFile.mkdirs(); writeText("original") }
        val code = temp.newFolder("code")
        copyPlugin2LinuxCode(installed, code)
        val guestEntry = code.resolve("lib/main.js")
        assertEquals("original", guestEntry.readText())
        guestEntry.writeText("guest")
        assertEquals("original", entry.readText())
    }
}
