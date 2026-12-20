package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.model.AgentFileReference
import io.github.mangi.nexo.agent.model.AgentFileReferenceKind
import io.github.mangi.nexo.application.prompt.PresetUnavailable
import io.github.mangi.nexo.application.prompt.PromptPresetAccess
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PromptPresetResourcesTest {
    private val access = PromptPresetAccess(object : PromptTemplateStore() {
        override fun preferences() = null
        override fun legacyBehavior() = ""
    }) { error("Pure resolution must not open a document") }

    @Test fun outputRequiresBothPersistedGrantsAndOtherKindsNeverRequestWrite() {
        val read = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
        val write = android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        for (kind in listOf(PromptPresetKind.FILE, PromptPresetKind.FOLDER, PromptPresetKind.OUTPUT)) {
            val output = kind == PromptPresetKind.OUTPUT
            assertEquals(if (output) read or write else read, access.grantFlags(kind))
            assertFalse(access.hasAccess(kind, read = false, write = true))
            assertEquals(!output, access.hasAccess(kind, read = true, write = false))
            assertTrue(access.hasAccess(kind, read = true, write = true))
        }
    }

    private val preset = PromptPresetResources("按周整理", listOf(
        PromptPresetReference(PromptPresetKind.FILE, "客户名单", "content://test/1"),
        PromptPresetReference(PromptPresetKind.FOLDER, "报告", "content://test/2"),
        PromptPresetReference(PromptPresetKind.OUTPUT, "共享", "content://test/3"),
        PromptPresetReference(PromptPresetKind.WEB, "example.org", "https://example.org/report"),
    ), listOf("read_file", "list_directory"), "PLAN")

    @Test fun presetWithoutReferencesRequiresNoFileReadAndKeepsComposerText() {
        val template = PromptTemplate(name = "weekly", preset = PromptPresetResources(requirements = "按周整理"))
        val prepared = access.resolve(template, "重点华东") { error("No files in this preset") }
        assertEquals("按周整理\n\n重点华东", prepared.request)
        assertTrue(prepared.files.isEmpty())
        assertSame(template, prepared.template)
    }

    @Test fun localRoundTripKeepsOnlyReferencesAndSharingDropsLocalDataAndSignedUrls() {
        assertEquals(preset, PromptPresetResources.fromJson(JSONObject(preset.json().toString())))
        val portable = preset.copy(requirements = "按周整理 token=PRIVATE",
            references = preset.references + PromptPresetReference(PromptPresetKind.WEB, "secure",
                "https://example.org/news?signature=PRIVATE")).portable()
        val exported = portable.json().toString()
        assertFalse(exported.contains("PRIVATE"))
        assertFalse(exported.contains("客户名单"))
        assertFalse(exported.contains("content:"))
        assertEquals(4, portable.references.count { it.missing })
        assertEquals(WorkflowMode.PLAN, portable.mode)
        assertEquals(preset.recommendedTools, portable.recommendedTools)
        assertEquals(portable, PromptPresetResources.fromJson(JSONObject(exported)).portable())
    }

    @Test fun repeatedUseResolvesAgainAndPreservesInputWithoutFetchingWebDuringAssembly() {
        val template = PromptTemplate(name = "周报", preset = preset)
        var resolved = 0
        for (version in 1..2) {
            val result = access.resolve(template, "这周重点写华东") { ref ->
                assertNotEquals(PromptPresetKind.WEB, ref.kind)
                resolved++
                AgentFileReference(ref.label, "/storage/v$version/${ref.label}",
                    if (ref.kind == PromptPresetKind.FILE) AgentFileReferenceKind.File else AgentFileReferenceKind.Directory,
                    sourceUri = ref.location)
            }
            assertTrue(result.files.all { it.absolutePath.startsWith("/storage/v$version/") })
            assertTrue(result.files.all { it.sourceUri == null })
            assertTrue(result.request.contains("输出目录 /storage/v$version/共享"))
            assertTrue(result.request.contains("https://example.org/report"))
            assertTrue(result.request.contains("read_file"))
            assertTrue(result.request.endsWith("这周重点写华东"))
            assertFalse(result.request.contains("content://"))
        }
        assertEquals(6, resolved)
    }

    @Test fun missingAccessAbortsWholeSubmissionWithNameAndNoPermissionEscalation() {
        val failure = runCatching {
            access.resolve(PromptTemplate(name = "周报", preset = preset), "继续") { null }
        }.exceptionOrNull()
        assertTrue(failure is PresetUnavailable && failure.message.orEmpty().contains("客户名单"))
        assertFalse(PromptPresetReference.validWeb("https://user:secret@example.org/"))
        assertFalse(PromptPresetReference.validWeb("file:///data/private"))
        assertTrue(PromptPresetResources.fromJson(null).isEmpty)
        assertNull(PromptPresetResources.fromJson(JSONObject().put("default_mode", "FULL_ACCESS")).mode)
    }
}
