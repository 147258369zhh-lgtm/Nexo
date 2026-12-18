package io.github.mangi.nexo.agent.runtime

/** Runtime compatibility aliases for transport observations shared with device integrations. */
internal typealias DeviceExecutionChannel = io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
internal typealias DeviceExecutionStage = io.github.zhh_lgtm.nexo.run.DeviceExecutionStage

internal class DeviceExecutionTrace {
    data class Observation(val channel: DeviceExecutionChannel, val stage: DeviceExecutionStage)

    private val delegate = io.github.zhh_lgtm.nexo.run.DeviceExecutionTrace()

    fun record(channel: DeviceExecutionChannel, stage: DeviceExecutionStage) {
        delegate.record(channel, stage)
    }

    fun snapshot(): List<Observation> = delegate.snapshot().map { Observation(it.channel, it.stage) }
}
