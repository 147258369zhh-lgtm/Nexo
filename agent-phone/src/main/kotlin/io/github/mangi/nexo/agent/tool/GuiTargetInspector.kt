package io.github.mangi.nexo.agent.tool

import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityClient
import io.github.mangi.nexo.agent.accessibility.UiNode as AccessibilityUiNode
import io.github.mangi.nexo.agent.device.RootShellDeviceController
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.util.concurrent.CancellationException
import org.json.JSONObject

/** Resolve policy context in the same display and coordinate space as gesture dispatch. */
object GuiTargetInspector {
    data class Observation(
        val displayId: Int,
        val coordinates: RootShellDeviceController.CoordinateSpace? = null,
        val elements: RootShellDeviceController.ElementObservation? = null,
    )

    suspend fun inspectForApproval(
        client: () -> AgentAccessibilityClient?,
        arguments: JSONObject,
        observation: (() -> Observation)?,
    ): LiveGuiContext? {
        return withContext(Dispatchers.IO) {
            val published = observation?.invoke() ?: Observation(
                arguments.optInt("display_id", -1).takeIf { it >= 0 } ?: android.view.Display.DEFAULT_DISPLAY,
            )
            inspect(client(), arguments, published)
        }
    }

    fun inspect(
        client: AgentAccessibilityClient?,
        arguments: JSONObject,
        observation: Observation,
    ): LiveGuiContext? {
        val display = observation.displayId
        val foreground = probe { client?.currentPackageName(display) }?.trim()?.takeIf(String::isNotEmpty)
        val index = arguments.optInt("index", -1).takeIf { it >= 0 }
        if (index != null) {
            val id = arguments.optString("observation_id").trim()
            val element = observation.elements?.takeIf { id.isNotBlank() && it.id == id }
                ?.nodes?.firstOrNull { it.index == index }
            if (element != null) {
                return LiveGuiContext(
                    foreground, label(element.text, element.desc, element.hint),
                    element.packageName.trim().ifEmpty { null }, element.viewId.trim().ifEmpty { null },
                )
            }
        }
        if (client == null) return null
        val nodes = probe { client.queryNodes(120, display) }.orEmpty()
        val target = when {
            index != null -> nodes.firstOrNull { it.index == index }
            arguments.has("x") || arguments.has("x1") -> probe {
                val point = point(arguments, observation.coordinates) {
                    checkNotNull(client.displaySize(display))
                }
                findNodeAtPoint(nodes, point.x, point.y)
            }
            else -> nodes.firstOrNull { it.focused }
        }
        return LiveGuiContext(
            foreground, target?.let(::resolveNodeLabel),
            target?.packageName?.trim()?.takeIf(String::isNotEmpty),
            target?.viewId?.trim()?.takeIf(String::isNotEmpty),
        )
    }

    private inline fun <T> probe(action: () -> T): T? = try {
        action()
    } catch (failure: Exception) {
        if (failure is CancellationException || failure is InterruptedException || failure is RunStopSignal) throw failure
        null
    }

    internal fun point(
        args: JSONObject,
        coordinates: RootShellDeviceController.CoordinateSpace?,
        dimensions: () -> Pair<Int, Int>,
    ): RootShellDeviceController.ScreenPoint {
        val space = args.optString("coordinate_space")
        fun map(x: String, y: String) = AgentCoordinateMapper.map(
            args.getInt(x), args.getInt(y), space, coordinates, dimensions,
        )
        if (args.has("x")) return map("x", "y")
        return AgentCoordinateMapper.center(map("x1", "y1"), map("x2", "y2"))
    }

    fun findNodeAtPoint(
        nodes: List<AccessibilityUiNode>,
        x: Int,
        y: Int,
    ): AccessibilityUiNode? {
        val hits = nodes.filter { node ->
            val b = node.bounds
            b.contains(x, y)
        }
        if (hits.isEmpty()) return null
        fun area(node: AccessibilityUiNode): Long =
            node.bounds.width().toLong().coerceAtLeast(1L) * node.bounds.height().toLong().coerceAtLeast(1L)
        val labeled = hits.filter { resolveNodeLabel(it) != null }
        return (if (labeled.isNotEmpty()) labeled else hits).minByOrNull(::area)
    }

    fun resolveNodeLabel(node: AccessibilityUiNode): String? = label(node.text, node.desc, node.hint)

    private fun label(rawText: String, rawDesc: String, rawHint: String): String? {
        val text = rawText.trim()
        val desc = rawDesc.trim()
        val hint = rawHint.trim()
        return when {
            text.length > 1 -> text
            desc.isNotEmpty() -> desc
            text.isNotEmpty() -> text
            hint.isNotEmpty() -> hint
            else -> null
        }
    }
}
