package io.github.mangi.nexo.agent.tool

data class LiveGuiContext(
    val foregroundPackage: String? = null,
    val targetNodeLabel: String? = null,
    val targetNodePackage: String? = null,
    val targetNodeViewId: String? = null,
)

class DisplayRoutingException : IllegalStateException("虚拟屏已断开；本次未操作主屏，请重新打开目标应用并观察")
