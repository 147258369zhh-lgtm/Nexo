package io.github.mangi.nexo.agent.terminal

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProotCommandBuilderTest {
    @org.junit.Before fun requirePosixHost() = assumePosixTestHost()
    @get:Rule val temporary = TemporaryFolder()

    @Test fun packagedExecutableReceivesQuotedGuestArgumentsAndPrivateLoader() {
        val native = temporary.newFolder("native")
        File(native, "libproot_exec.so").apply {
            writeText("#!/bin/sh\nprintf '%s\\n' \"\$PROOT_LOADER\" \"\$PROOT_TMP_DIR\" \"\$@\"\n")
            setExecutable(true)
        }
        File(native, "libproot_loader.so").apply { writeText("loader"); setExecutable(true) }
        val workspace = File(temporary.root, "workspace 'with quotes")
        val tmp = File(temporary.root, "tmp")
        val rootfs = File(temporary.root, "rootfs 'quote").path
        val command = "printf '%s' '\$(touch /unexpected)'"
        val script = ProotCommandBuilder.payload(rootfs, command, nativeDirectory = native, workspace = workspace.path, tempDirectory = tmp)
        val process = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
        val args = process.inputStream.bufferedReader().readLines()
        assertEquals(0, process.waitFor())
        assertEquals(File(native, "libproot_loader.so").path, args[0])
        assertEquals(tmp.path, args[1])
        assertTrue(args.contains(rootfs))
        assertTrue(args.contains("${workspace.path}:/workspace"))
        assertTrue(args.contains("--kill-on-exit"))
        assertEquals(command, args.last())
        assertTrue(workspace.isDirectory)
        assertFalse(script.contains("su -c"))
    }

    @Test fun publicSharesRequireExplicitAndroidStorageGrant() {
        assertFalse(ProotCommandBuilder.permittedSharedSource("/storage/emulated/0/Documents", false))
        assertFalse(ProotCommandBuilder.permittedSharedSource("/sdcard/Documents", false))
        assertTrue(ProotCommandBuilder.permittedSharedSource("/storage/emulated/0/Documents", true))
        assertTrue(ProotCommandBuilder.permittedSharedSource(temporary.root.path, false))
    }

    @Test fun guestAdbShimLimitsOnlyItsChildAndForwardsArguments() {
        val native = temporary.newFolder("native-adb")
        val adb = File(native, "libnexo_adb_exec.so").apply {
            writeText("#!/bin/sh\nprintf '%s\\n' \"\$GOMEMLIMIT\" \"\$GOGC\" \"\$@\"\n")
            setExecutable(true)
        }
        val tmp = temporary.newFolder("adb-tmp")
        val payload = ProotCommandBuilder.payload("/rootfs", "true", nativeDirectory = native, tempDirectory = tmp)
        assertTrue(payload.contains(":/usr/local/bin/adb"))
        val shim = File(tmp, "nexo-guest-adb")
        val hostShim = File(tmp, "host-test-shim")
        hostShim.writeText(shim.readText().replace("/usr/local/lib/nexo-adb", "'${adb.path.replace("'", "'\\''")}'"))
        val process = ProcessBuilder("sh", hostShim.path, "argument with spaces").apply {
            environment()["GOMEMLIMIT"] = "999MiB"
            environment()["GOGC"] = "999"
        }.start()
        assertEquals(listOf("64MiB", "50", "argument with spaces"), process.inputStream.bufferedReader().readLines())
        assertEquals(0, process.waitFor())
        assertFalse(payload.contains("'GOMEMLIMIT=64MiB'"))
    }

    @Test fun missingNativeComponentsFailBeforeGuestLaunch() {
        val process = ProcessBuilder("sh", "-c", ProotCommandBuilder.payload("/rootfs", "echo hello", nativeDirectory = null)).start()
        assertEquals(127, process.waitFor())
        assertEquals("NEXO_PROOT_UNAVAILABLE", process.errorStream.bufferedReader().readText().trim())
    }

    @Test fun extraReadOnlyMountGuardRejectsUnsafeTargetsAndStrictModeFailsClosed() {
        val native = temporary.newFolder("native-ro")
        File(native, "libproot_exec.so").apply { writeText("#!/bin/sh\nexit 0\n"); setExecutable(true) }
        File(native, "libproot_loader.so").apply { writeText("loader"); setExecutable(true) }
        val pluginCode = temporary.newFolder("plugin-code")

        assertFalse(ProotCommandBuilder.SUPPORTS_KERNEL_READ_ONLY_MOUNTS)
        assertTrue(ProotCommandBuilder.isValidExtraReadOnlyMount(pluginCode.path, "/nexo-plugin/code", false))
        assertFalse(ProotCommandBuilder.isValidExtraReadOnlyMount(pluginCode.path, "/../escape", false))
        assertFalse(ProotCommandBuilder.isValidExtraReadOnlyMount(pluginCode.path, "/workspace/shadow", false))
        assertFalse(ProotCommandBuilder.isValidExtraReadOnlyMount(pluginCode.path, "/proc/override", false))
        assertFalse(ProotCommandBuilder.isValidExtraReadOnlyMount("/sdcard/Download", "/nexo-plugin/dl", false))
        assertTrue(ProotCommandBuilder.isValidExtraReadOnlyMount("/sdcard/Download", "/nexo-plugin/dl", true))

        val strictPayload = ProotCommandBuilder.payload(
            rootfsPath = "/rootfs",
            command = "echo ok",
            nativeDirectory = native,
            extraReadOnlyMounts = mapOf(pluginCode.path to "/nexo-plugin/code"),
            strictReadOnlyMounts = true,
        )
        val proc = ProcessBuilder("sh", "-c", strictPayload).start()
        assertEquals(126, proc.waitFor())
        assertEquals("NEXO_PROOT_RO_MOUNT_UNSUPPORTED", proc.errorStream.bufferedReader().readText().trim())
    }

    @Test fun thirdPartyIsolationBindsOnlyPluginDataAndIsolatedResolvConf() {
        val native = temporary.newFolder("native-iso")
        File(native, "libproot_exec.so").apply { writeText("#!/bin/sh\nexit 0\n"); setExecutable(true) }
        File(native, "libproot_loader.so").apply { writeText("loader"); setExecutable(true) }
        val pluginData = temporary.newFolder("plugin-data")
        val tmp = temporary.newFolder("tmp-iso")
        val payload = ProotCommandBuilder.payload(
            rootfsPath = "/rootfs",
            command = "python3 main.py",
            nativeDirectory = native,
            workspace = File(temporary.root, "ws").path,
            inputsWorkspace = File(temporary.root, "inputs").path,
            tempDirectory = tmp,
            publicStorageGranted = true,
            extraWritableMounts = mapOf(pluginData.path to "/nexo-plugin-data"),
            isolateFromHostStorage = true,
            restrictDirectNetwork = true,
        )
        assertTrue(payload.contains("${pluginData.path}:/nexo-plugin-data"))
        assertTrue(payload.contains("nexo-isolated-resolv.conf:/etc/resolv.conf"))
        assertTrue(payload.contains("NEXO_NETWORK_ISOLATED=1"))
        assertFalse(payload.contains(":/workspace"))
        assertFalse(payload.contains(":/nexo-inputs"))
        assertFalse(payload.contains("/storage/emulated/0"))
    }
}
