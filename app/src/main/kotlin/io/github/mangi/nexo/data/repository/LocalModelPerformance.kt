package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.localModelNativeBenchmark

internal object LocalModelPerformanceMonitor : LocalModelPerformance(
    providerById = { ProviderRepository.providerById(it) },
    nativeBenchmark = NativePerformance::benchmarkOnDevice,
)

private object NativePerformance {
    suspend fun benchmarkOnDevice(record: LocalModelRecord): LocalModelPerformanceResult {
        val config = requireNotNull(RuntimeConfigRepository.runtimeConfigForSelection(record.boundModelSelectionId)) {
            "本地模型尚未连接到可用的模型选择器"
        }
        val context = io.github.mangi.nexo.agent.runtime.AgentAppContext.resolve()
        val before = context?.let { runCatching { LocalModelPerformanceMonitor.capture(it) }.getOrNull() }
        val result = localModelNativeBenchmark.benchmark(record, config)
        val after = context?.let { runCatching { LocalModelPerformanceMonitor.capture(it) }.getOrNull() }
        return result.copy(temperatureBeforeC = before?.batteryTemperatureC,
            temperatureAfterC = after?.batteryTemperatureC)
    }
}
