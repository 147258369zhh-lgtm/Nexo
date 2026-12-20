package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.capability.ApiConnectorService
import io.github.mangi.nexo.agent.capability.appSecretCustodian
import android.content.Context
import io.github.mangi.nexo.agent.capability.ApiConnectorSnapshot
import io.github.mangi.nexo.agent.capability.ApiToolExecutor
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.connectorTool
import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.mcp.McpServerManager
import io.github.mangi.nexo.agent.memory.LocalEmbeddingMemoryProvider
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingRegistry
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.LocalEmbeddingRuntime
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntime
import io.github.mangi.nexo.agent.voice.SpeechCredentialPolicy
import io.github.zhh_lgtm.nexo.voice.pcmToWav
import io.github.mangi.nexo.agent.voice.recognizeSpeechFile
import io.github.mangi.nexo.agent.voice.synthesizeSpeech
import io.github.mangi.nexo.agent.voice.validateSpeechSettings
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID

internal object MiniAppBrokerExtensionDefaults {
    private const val MAX_AUDIO_BYTES = 16 * 1024 * 1024
    private const val TTS_SAMPLE_RATE = 24_000

    internal fun defaultEmbeddingInvoker(appContext: Context): MiniAppEmbeddingInvoker = MiniAppEmbeddingInvoker { text ->
        val provider = MemoryEmbeddingRegistry.provider
        val ready = try {
            provider?.isReady() == true
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException ||
                failure is InterruptedException || failure is io.github.zhh_lgtm.nexo.run.RunStopSignal
            ) throw failure
            android.util.Log.w("NexoPlugin2", "Embedding readiness unavailable: " + failure.javaClass.simpleName)
            false
        }
        if (provider != null && ready) {
            val vec = provider.embed(text)
            if (vec != null && vec.isNotEmpty()) {
                return@MiniAppEmbeddingInvoker MiniAppEmbeddingOutput(vec, provider.modelId, "registry")
            }
        }
        val record = LocalEmbeddingMemoryProvider.resolveInstalledEmbeddingRecord(appContext)
            ?: throw Plugin2InvocationDenied("宿主尚未配置可用向量模型", "PLUGIN2_EMBEDDING_UNAVAILABLE")
        val res = LocalEmbeddingRuntime.embed(appContext, record, text)
        MiniAppEmbeddingOutput(res.vector, "local:${record.id}", res.backend)
    }

    internal fun defaultAsrInvoker(appContext: Context): MiniAppAsrInvoker = MiniAppAsrInvoker { audioBytes, language ->
        val base = SpeechSettingsRepository.settings()
        val effective = if (language != null) base.copy(language = language) else base
        val started = System.currentTimeMillis()
        if (effective.asr == AsrProvider.LOCAL || LocalSpeechRuntime.isLocalAsrReady(effective)) {
            val pcm16 = extractPcm16FromWavOrRaw(audioBytes)
            val text = LocalSpeechRuntime.transcribe(effective, pcm16)
            return@MiniAppAsrInvoker MiniAppAsrOutput(
                text = text,
                provider = "local",
                durationMs = (System.currentTimeMillis() - started).coerceAtLeast(0L),
            )
        }
        if (RuntimeInvocationScope.controller?.isOnDeviceOnly == true) {
            throw Plugin2InvocationDenied("当前仅限本机模式，已阻止云端语音识别", "PLUGIN2_ON_DEVICE_ONLY")
        }
        val credentials = SpeechCredentialPolicy.resolve(
            appContext,
            effective,
            SpeechSettingsRepository.credentials(appContext),
            synthesis = false,
        )
        val wav = if (isWavContainer(audioBytes)) audioBytes else pcmToWav(audioBytes)
        val text = recognizeSpeechFile(appContext, effective, credentials, wav) {}
        MiniAppAsrOutput(
            text = text,
            provider = effective.asr.name.lowercase(Locale.ROOT),
            durationMs = (System.currentTimeMillis() - started).coerceAtLeast(0L),
        )
    }

    internal fun defaultTtsInvoker(appContext: Context): MiniAppTtsInvoker = MiniAppTtsInvoker { text, voice, language, speed ->
        val base = SpeechSettingsRepository.settings()
        if (base.tts == TtsProvider.NONE) {
            throw Plugin2InvocationDenied("宿主尚未配置语音合成服务", "PLUGIN2_TTS_UNAVAILABLE")
        }
        if (base.tts != TtsProvider.LOCAL && RuntimeInvocationScope.controller?.isOnDeviceOnly == true) {
            throw Plugin2InvocationDenied("当前仅限本机模式，已阻止云端语音合成", "PLUGIN2_ON_DEVICE_ONLY")
        }
        val effective = base.copy(
            language = language ?: base.language,
            localTtsVoiceId = voice ?: base.localTtsVoiceId,
            localTtsLocale = language ?: base.localTtsLocale,
            localTtsRate = speed ?: base.localTtsRate,
        )
        val credentials = SpeechCredentialPolicy.resolve(
            appContext,
            effective,
            SpeechSettingsRepository.credentials(appContext),
            synthesis = true,
        )
        validateSpeechSettings(effective, credentials, synthesis = true)
        val pcm = ByteArrayOutputStream()
        synthesizeSpeech(effective, credentials, text) { chunk ->
            if (pcm.size() + chunk.size > MAX_AUDIO_BYTES) {
                throw Plugin2InvocationDenied("合成音频超过安全上限", "PLUGIN2_AUDIO_TOO_LARGE")
            }
            pcm.write(chunk)
        }
        MiniAppTtsOutput(
            wavBytes = pcmToWav(pcm.toByteArray(), TTS_SAMPLE_RATE),
            provider = effective.tts.name.lowercase(Locale.ROOT),
            sampleRateHz = TTS_SAMPLE_RATE,
        )
    }

    internal fun defaultBusToolExecutor(appContext: Context): MiniAppBusToolExecutor =
        MiniAppBusDispatch(
            mcp = { server, tool, args -> McpServerManager.callTool(server, tool, args) },
            connector = { connectorTool(appContext).execute(it) },
            executeBound = { kind, toolId, args ->
                val executor = when (kind) {
                    CapabilityBusKind.OPENAPI -> {
                        val snapshot = ApiConnectorSnapshot.load(ApiConnectorService(appContext))
                        ApiToolExecutor(appContext, snapshot)
                    }
                    CapabilityBusKind.MAIL -> MailCapabilityBusAdapter.binding(
                        appContext, appSecretCustodian(appContext), RuntimeInvocationScope::isEgressRecipientCurrent,
                    ).executor
                    CapabilityBusKind.CLOUD_DRIVE -> CloudDriveCapabilityBusAdapter.binding(
                        appSecretCustodian(appContext), RuntimeInvocationScope::isEgressRecipientCurrent,
                    ).executor
                    else -> error("Unexpected bound capability: $kind")
                }
                executor.use {
                    if (kind == CapabilityBusKind.OPENAPI && !it.contains(toolId)) {
                        throw Plugin2InvocationDenied("OpenAPI 工具未激活：$toolId", "PLUGIN2_BUS_TARGET_UNAPPROVED")
                    }
                    it.execute(AgentToolProtocol.ToolCall("p2bus-${UUID.randomUUID()}", toolId, args.toString())).content
                }
            },
        )

    private fun isWavContainer(bytes: ByteArray): Boolean =
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'A'.code.toByte() &&
            bytes[10] == 'V'.code.toByte() && bytes[11] == 'E'.code.toByte()

    private fun extractPcm16FromWavOrRaw(bytes: ByteArray): ByteArray {
        if (!isWavContainer(bytes) || bytes.size <= 44) return bytes
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = buf.getInt(pos + 4).coerceAtLeast(0)
            val dataStart = pos + 8
            if (id == "data" && dataStart <= bytes.size) {
                val end = dataStart + minOf(size, bytes.size - dataStart)
                return bytes.copyOfRange(dataStart, end)
            }
            val padded = size + (size and 1)
            val next = dataStart + padded
            if (next <= pos) break
            pos = next
        }
        return bytes.copyOfRange(44, bytes.size)
    }
}
