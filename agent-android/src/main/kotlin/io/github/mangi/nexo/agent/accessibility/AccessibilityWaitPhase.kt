package io.github.mangi.nexo.agent.accessibility

enum class AccessibilityWaitPhase(val wireValue: String) {
    WAITING("waiting"),
    RESTORED("restored"),
    TIMED_OUT("timed_out"),
    CANCELLED("cancelled");

    companion object {
        fun fromWireValue(value: String?): AccessibilityWaitPhase? =
            entries.firstOrNull { it.wireValue == value }
    }
}
