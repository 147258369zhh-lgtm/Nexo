package io.github.mangi.nexo.agent.runtime

enum class GuiControlStatus(val wireValue: String) {
    Waiting("waiting"),
    Acquired("acquired"),
    Released("released"),
    UserPaused("user_paused");

    companion object {
        fun fromWireValue(value: String): GuiControlStatus? = entries.firstOrNull { it.wireValue == value }
    }
}
