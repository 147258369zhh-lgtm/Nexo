package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityAuthMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MiniAppBrokerExtensionsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun workspaceAudioEnforcesBoundedReadAndConfinedWrite() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val manifest = Plugin2ManifestParser.parse(
            """{"manifestVersion":1,"id":"dev.audio","name":"Audio","version":"1.0.0",
                "contributes":{},"miniApp":{"entry":"pages/index.html","permissions":["workspace.tools"]}}""",
        )
        val record = Plugin2Record(manifest.id, manifest.version, true, true, "dev", "", "", 1L, 1L, manifest = manifest)
        val permissions = MiniAppPermissionStore(context)
        permissions.setGrant(record.id, MiniAppPermissions.WORKSPACE_TOOLS, true)
        val root = temp.newFolder("workspace")
        val workspace = MiniAppWorkspaceTools({ root }, { error("unused artifact bus") }, { "audio/wav" })
        var received = byteArrayOf()
        var syntheses = 0
        var revokeOnSynthesis = false
        val extensions = MiniAppBrokerExtensions(
            store = Plugin2Store(context, syncProvider = { _, _ -> }),
            permissions = permissions,
            workspaceTools = workspace,
            embeddingInvoker = MiniAppEmbeddingInvoker { error("unused") },
            asrInvoker = MiniAppAsrInvoker { bytes, _ -> received = bytes; MiniAppAsrOutput("ok", "test") },
            ttsInvoker = MiniAppTtsInvoker { _, _, _, _ ->
                syntheses++
                if (revokeOnSynthesis) {
                    permissions.setGrant(record.id, MiniAppPermissions.WORKSPACE_TOOLS, false)
                    permissions.setGrant(record.id, MiniAppPermissions.WORKSPACE_TOOLS, true)
                }
                MiniAppTtsOutput(byteArrayOf(1, 2), "test")
            },
            busRegistryProvider = MiniAppBusRegistryProvider {
                listOf(UnifiedCapabilityRegistration(
                    "alias", CapabilityBusKind.MCP_HTTP, "fixture", "fixture", CapabilityAuthMode.NONE,
                    enabled = true, credentialConfigured = true, toolIds = listOf("root.exec"),
                ))
            },
            busToolExecutor = MiniAppBusToolExecutor { _, _, _ -> error("unused") },
        )
        suspend fun call(method: String, args: JSONObject) = extensions.execute(record, method, args, {}) { _, _ -> JSONObject() }
        val audio = File(root, "in.wav").apply { writeBytes(byteArrayOf(3, 4)) }
        call("speech.asr", JSONObject().put("workspacePath", "in.wav"))
        assertArrayEquals(byteArrayOf(3, 4), received)
        received = byteArrayOf()
        val staleRead = assertThrows(Plugin2InvocationDenied::class.java) {
            runBlocking {
                extensions.execute(record, "speech.asr", JSONObject().put("workspacePath", "in.wav"), {
                    permissions.setGrant(record.id, MiniAppPermissions.WORKSPACE_TOOLS, false)
                    permissions.setGrant(record.id, MiniAppPermissions.WORKSPACE_TOOLS, true)
                }) { _, _ -> error("unused") }
            }
        }
        assertEquals("PLUGIN2_GRANT_CHANGED", staleRead.code)
        assertArrayEquals(byteArrayOf(), received)
        RandomAccessFile(audio, "rw").use { it.setLength(16L * 1024 * 1024 + 1) }
        val tooLarge = assertThrows(Plugin2InvocationDenied::class.java) {
            runBlocking { call("speech.asr", JSONObject().put("workspacePath", "in.wav")) }
        }
        assertEquals("PLUGIN2_AUDIO_TOO_LARGE", tooLarge.code)
        call("speech.tts", JSONObject().put("text", "hello").put("workspacePath", "nested/out.wav"))
        assertArrayEquals(byteArrayOf(1, 2), File(root, "nested/out.wav").readBytes())
        val escaped = assertThrows(Plugin2InvocationDenied::class.java) {
            runBlocking { call("speech.tts", JSONObject().put("text", "hello").put("workspacePath", "../out.wav")) }
        }
        assertEquals("PLUGIN2_WORKSPACE_PATH_ESCAPED", escaped.code)
        assertEquals(1, syntheses)
        revokeOnSynthesis = true
        val revoked = assertThrows(Plugin2InvocationDenied::class.java) {
            runBlocking { call("speech.tts", JSONObject().put("text", "hello").put("workspacePath", "revoked.wav")) }
        }
        assertEquals("PLUGIN2_GRANT_CHANGED", revoked.code)
        org.junit.Assert.assertFalse(File(root, "revoked.wav").exists())
        val alias = assertThrows(Plugin2InvocationDenied::class.java) {
            runBlocking { call("bus.call", JSONObject().put("target", "alias")) }
        }
        assertEquals("PLUGIN2_HOST_PRIVILEGE_DENIED", alias.code)
    }
}
