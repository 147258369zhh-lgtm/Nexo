package io.github.zhh_lgtm.nexo.run

enum class DeviceExecutionChannel(val wireName: String) {
    ACCESSIBILITY("accessibility"),
    ROOT("root"),
    WIRELESS_ADB("wireless_adb"),
    VIRTUAL_DISPLAY_RPC("virtual_display_rpc"),
    PRIVILEGED_SERVER("privileged_server"),
}

enum class DeviceExecutionStage(val wireName: String) {
    SERVICE_ENTERED("service_entered"),
    PROCESS_STARTED("process_started"),
    ROOT_VERIFIED("root_verified"),
    REQUEST_STARTED("request_started"),
    REQUEST_ACCEPTED("request_accepted"),
    REPLY_RECEIVED("reply_received"),
}

/** A bounded, insertion-ordered set of trusted transport observations for one tool invocation. */
class DeviceExecutionTrace {
    data class Observation(val channel: DeviceExecutionChannel, val stage: DeviceExecutionStage)

    private val observations = linkedSetOf<Observation>()

    @Synchronized
    fun record(channel: DeviceExecutionChannel, stage: DeviceExecutionStage) {
        observations += Observation(channel, stage)
    }

    @Synchronized
    fun snapshot(): List<Observation> = observations.toList()
}
