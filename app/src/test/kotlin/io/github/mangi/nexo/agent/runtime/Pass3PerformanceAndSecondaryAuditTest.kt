package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.NexoCapabilityDirectory
import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import io.github.mangi.nexo.agent.capability.CloudCapabilityCache
import io.github.mangi.nexo.agent.capability.appSecretCustodian
import io.github.mangi.nexo.agent.capability.appCapabilityDirectory
import android.app.Application
import io.github.mangi.nexo.agent.capability.cloudCapabilityCache
import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentProviderClient
import io.github.mangi.nexo.agent.model.EndpointKind
import io.github.mangi.nexo.agent.model.ProviderCapabilities
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderResponse
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.agent.subagent.SubagentExecutor
import io.github.mangi.nexo.agent.subagent.SubagentProfile
import io.github.mangi.nexo.agent.subagent.SubagentSessionStore
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import io.github.mangi.nexo.data.model.CloudToolsRuntimeConfig
import io.github.mangi.nexo.data.model.CloudToolsSettings
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.ResolvedSubagentConfig
import io.github.mangi.nexo.data.repository.SubagentConfigSource
import io.github.mangi.nexo.ui.markdown.LatexToUnicodeFormatter
import io.github.mangi.nexo.ui.markdown.MarkdownParagraph
import io.github.mangi.nexo.ui.markdown.StreamingGfmParserSession
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Pass3PerformanceAndSecondaryAuditTest {

    @Test
    fun latexSingleArgCommandsDoNotSwallowFollowingBracedGroups(): Unit {
        assertEquals("speed = (d)/(t)", LatexToUnicodeFormatter.format("""\text{speed} = \frac{d}{t}"""))
        assertEquals("H₂O", LatexToUnicodeFormatter.format("""\mathrm{H}_2\mathrm{O}"""))
        assertEquals("F = ma", LatexToUnicodeFormatter.format("""\mathbf{F} = m\mathbf{a}"""))
        assertEquals("√(x² + y²)", LatexToUnicodeFormatter.format("""\sqrt{x^2 + y^2}"""))
        assertEquals("√(8)", LatexToUnicodeFormatter.format("""\sqrt[3]{8}"""))
        assertEquals("(1)/(2)", LatexToUnicodeFormatter.format("""\textbackslash \frac{1}{2}"""))
    }

    @Test
    fun latexFormatterHandlesEmptyPlainAndMalformedInputsSafely(): Unit {
        assertEquals("", LatexToUnicodeFormatter.format("   "))
        assertEquals("plain text 123", LatexToUnicodeFormatter.format("  plain text 123  "))
        assertEquals("x² + y₁", LatexToUnicodeFormatter.format("x^2 + y_1"))
        // Unclosed brace must never crash or hang
        assertEquals("speed", LatexToUnicodeFormatter.format("""\text{speed"""))
    }

    @Test
    fun markdownInlineFootnoteFastPathPreservesPlainAndFootnoteRendering(): Unit {
        val plain = StreamingGfmParserSession().parse("普通文本 **加粗** 与 `code`", isComplete = true)
            .document.blocks.filterIsInstance<MarkdownParagraph>().single()
        assertEquals(
            "普通文本 加粗 与 code",
            plain.text.text.replace('\u2009', ' ').replace(Regex("\\s+"), " ").trim(),
        )
        assertTrue(
            plain.text.getStringAnnotations(0, plain.text.length).none { it.tag == "NEXO_FOOTNOTE" },
        )

        val withFootnote = StreamingGfmParserSession().parse(
            "结论见注释[^1]，代码 ``[^1]`` 不应替换。\n\n[^1]: 这是脚注说明",
            isComplete = true,
        ).document.blocks.filterIsInstance<MarkdownParagraph>().first()
        assertTrue(withFootnote.text.text.contains("结论见注释"))
        assertTrue(withFootnote.text.text.contains("[^1]"))
        val footnoteAnnotations = withFootnote.text.getStringAnnotations(0, withFootnote.text.length)
            .filter { it.tag == "NEXO_FOOTNOTE" }
        assertEquals(1, footnoteAnnotations.size)
        assertEquals("1", footnoteAnnotations.single().item)
    }

    @Test
    fun subagentExecutorPropagatesCoroutineCancellationDuringConfigProviderAndReleasesLock(): Unit = runBlocking {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        val conversationKey = "pass3-cancel-config"
        val session = SubagentSessionStore.create(conversationKey, SubagentProfile.EXPLORE)
        SubagentSessionStore.complete(conversationKey, session, emptyList())
        val parent = AgentRunController()

        val executor = SubagentExecutor(
            conversationKey = conversationKey,
            parentController = parent,
            configProvider = { _, _, _, _, _ -> throw CancellationException("scope cancelled during config") },
            capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
            baseToolExecutor = AgentToolProtocol.ToolExecutor { AgentToolProtocol.ToolResult("{\"ok\":true}") },
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            mcpTools = JSONArray(),
            executionContext = null,
            onProgress = {},
        )

        try {
            executor.execute(
                1,
                AgentToolProtocol.ToolCall(
                    id = "call-cancel-cfg",
                    name = "subagent",
                    argumentsJson = JSONObject()
                        .put("resume", session.subagentId)
                        .put("description", "test cancel during config")
                        .put("prompt", "check")
                        .toString(),
                ),
            )
            fail("Expected CancellationException to propagate out of SubagentExecutor")
        } catch (expected: CancellationException) {
            assertTrue(expected.message.orEmpty().contains("scope cancelled during config"))
        }
        assertFalse("Subagent running lock must be released on CancellationException", session.running.get())
    }

    @Test
    fun subagentExecutorPropagatesCoroutineCancellationDuringChildRunAndReleasesLock(): Unit = runBlocking {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        val conversationKey = "pass3-cancel-run"
        val session = SubagentSessionStore.create(conversationKey, SubagentProfile.EXPLORE)
        SubagentSessionStore.complete(conversationKey, session, emptyList())
        val parent = AgentRunController()
        val cfg = ModelConfig(
            baseUrl = "https://example.invalid/v1",
            apiKey = "sk-test",
            model = "test-model",
            systemPrompt = "",
            providerId = "test-provider",
            providerName = "Test",
            supportsTools = true,
            autoCompactionEnabled = false,
        )
        val cancellingProvider = object : AgentProviderClient {
            override val id = "pass3-cancel-fixture"
            override val capabilities = ProviderCapabilities(
                endpoint = EndpointKind.CHAT_COMPLETIONS,
                streamingText = true,
                streamingToolCalls = true,
                imageInput = false,
                toolResultImages = false,
                strictTools = false,
                parallelToolCalls = false,
            )
            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                throw CancellationException("scope cancelled during child run")
            }
        }
        val executor = SubagentExecutor(
            conversationKey = conversationKey,
            parentController = parent,
            configProvider = { _, _, _, _, _ ->
                ResolvedSubagentConfig(cfg, SubagentConfigSource.PRIMARY, SubagentConfigSource.PRIMARY)
            },
            capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
            baseToolExecutor = AgentToolProtocol.ToolExecutor { AgentToolProtocol.ToolResult("{\"ok\":true}") },
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            mcpTools = JSONArray(),
            executionContext = null,
            onProgress = {},
            providerFactory = { cancellingProvider },
        )

        try {
            executor.execute(
                1,
                AgentToolProtocol.ToolCall(
                    id = "call-cancel-run",
                    name = "subagent",
                    argumentsJson = JSONObject()
                        .put("resume", session.subagentId)
                        .put("description", "test cancel during run")
                        .put("prompt", "check")
                        .toString(),
                ),
            )
            fail("Expected CancellationException to propagate out of child execution")
        } catch (expected: CancellationException) {
            assertTrue(expected.message.orEmpty().contains("scope cancelled during child run"))
        }
        assertFalse("Subagent running lock must be released on CancellationException", session.running.get())
    }

    @Test
    fun directoryLoadsCloudConfigOnlyOnceAndOnlyForMatchingTools() {
        val app = RuntimeEnvironment.getApplication()
        var loads = 0
        val directory = NexoCapabilityDirectory(
            tools = NexoToolDescriptors,
            custodian = { appSecretCustodian(app) },
            registrations = { emptyList() },
            captureAvailability = { { _ -> null } },
            cloud = CloudCapabilityCache({ 1L }, { null }) {
                loads++
                null
            },
        )
        assertTrue(directory.list("read_file").any { it.id == "read_file" })
        assertEquals(0, loads)
        val tools = directory.list("cloud").associateBy { it.id }
        assertFalse(tools.getValue("cloud_media").available)
        assertFalse(tools.getValue("cloud_document").available)
        assertEquals(1, loads)
    }

    @Test
    fun capabilityDirectoryCloudConfigCacheHonorsTtlAndImmediateGenerationInvalidation(): Unit {
        val app = RuntimeEnvironment.getApplication()
        val directory = appCapabilityDirectory(app)
        assertSame(directory, appCapabilityDirectory(app.applicationContext))
        val cache = cloudCapabilityCache(app)
        cache.invalidate()
        val loads = AtomicInteger(0)
        val loader = {
            loads.incrementAndGet()
            CloudToolsRuntimeConfig(CloudToolsSettings(enabled = true), CloudToolsCredentials())
        }

        val first = cache.current(nowNanos = 1_000_000_000L, loader = loader)
        val second = cache.current(nowNanos = 2_000_000_000L, loader = loader)
        assertSame(first, second)
        assertEquals(1, loads.get())

        // Settings/credential mutation bumps generation -> immediate cache miss even within TTL
        CloudToolsSettingsRepository.bumpCacheGeneration()
        val afterMutation = cache.current(nowNanos = 2_500_000_000L, loader = loader)
        assertNotSame(first, afterMutation)
        assertEquals(2, loads.get())

        // Advancing beyond 3s TTL -> refreshes
        val afterTtl = cache.current(nowNanos = 6_000_000_000L, loader = loader)
        assertNotSame(afterMutation, afterTtl)
        assertEquals(3, loads.get())

        // Transient failure must not poison cache and CancellationException must propagate
        cache.invalidate()
        val failed = cache.current(nowNanos = 7_000_000_000L, loader = { throw IllegalStateException("transient") })
        assertEquals(null, failed)
        val recovered = cache.current(nowNanos = 7_100_000_000L, loader = loader)
        assertTrue(recovered != null)
        assertEquals(4, loads.get())

        cache.invalidate()
        try {
            cache.current(nowNanos = 8_000_000_000L, loader = { throw CancellationException("cancelled") })
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // expected
        }
    }
}
