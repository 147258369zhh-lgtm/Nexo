package io.github.mangi.nexo.agent.device.privileged

import android.content.Context
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedOpResult
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcOp
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcResponse
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTaskInfo
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedVirtualDisplayOps
import org.json.JSONArray

/**
 * Concrete `:app` implementation of [PrivilegedVirtualDisplayOps] backed by
 * [NexoPrivilegedServerClient] (`uid=0` Root or `uid=2000` Wireless ADB).
 */
class NexoPrivilegedVirtualDisplayOps(
    private val context: Context? = null,
    private val client: NexoPrivilegedServerClient = NexoPrivilegedServerClient.default(),
) : PrivilegedVirtualDisplayOps {

    override fun activeTier(): PrivilegedTier = client.activeTier(context)

    override fun isServerConnected(): Boolean = client.currentHealth().isConnected

    override fun injectTap(displayId: Int, x: Int, y: Int): PrivilegedOpResult =
        client.execute(
            context,
            PrivilegedRpcOp.INPUT_TAP,
            mapOf("display_id" to displayId.toString(), "x" to x.toString(), "y" to y.toString()),
        ).toOpResult()

    override fun injectLongPress(displayId: Int, x: Int, y: Int, durationMs: Int): PrivilegedOpResult =
        client.execute(
            context,
            PrivilegedRpcOp.INPUT_LONG_PRESS,
            mapOf(
                "display_id" to displayId.toString(),
                "x" to x.toString(),
                "y" to y.toString(),
                "duration_ms" to durationMs.toString(),
            ),
        ).toOpResult()

    override fun injectSwipe(
        displayId: Int,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int,
    ): PrivilegedOpResult =
        client.execute(
            context,
            PrivilegedRpcOp.INPUT_SWIPE,
            mapOf(
                "display_id" to displayId.toString(),
                "x1" to x1.toString(),
                "y1" to y1.toString(),
                "x2" to x2.toString(),
                "y2" to y2.toString(),
                "duration_ms" to durationMs.toString(),
            ),
        ).toOpResult()

    override fun injectKey(displayId: Int, keyCode: Int, metaState: Int): PrivilegedOpResult =
        client.execute(
            context,
            PrivilegedRpcOp.INPUT_KEY,
            mapOf(
                "display_id" to displayId.toString(),
                "key_code" to keyCode.toString(),
                "meta_state" to metaState.toString(),
            ),
        ).toOpResult()

    override fun injectText(displayId: Int, text: String): PrivilegedOpResult =
        client.execute(
            context,
            PrivilegedRpcOp.INPUT_TEXT,
            mapOf("display_id" to displayId.toString(), "text" to text),
        ).toOpResult()

    override fun captureDisplayPng(displayId: Int): ByteArray? {
        val response = client.execute(
            context,
            PrivilegedRpcOp.SCREENSHOT,
            mapOf("display_id" to displayId.toString()),
        )
        val encoded = response.binaryBase64?.takeIf { response.ok && it.isNotBlank() } ?: return null
        return runCatching { PrivilegedRpcFraming.decodeBase64(encoded) }.getOrNull()
    }

    override fun queryTopPackageOnDisplay(displayId: Int): String? {
        val response = client.execute(
            context,
            PrivilegedRpcOp.QUERY_TOP_ACTIVITY,
            mapOf("display_id" to displayId.toString()),
        )
        if (!response.ok) return null
        return response.payload["package"]?.takeIf { it.isNotBlank() }
    }

    override fun queryTasks(displayId: Int?): List<PrivilegedTaskInfo> {
        val params = if (displayId != null) mapOf("display_id" to displayId.toString()) else emptyMap()
        val response = client.execute(context, PrivilegedRpcOp.QUERY_TASKS, params)
        if (!response.ok) return emptyList()
        val raw = response.payload["tasks_json"].orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    add(
                        PrivilegedTaskInfo(
                            taskId = item.optInt("task_id", -1),
                            displayId = item.optInt("display_id", 0),
                            packageName = item.optString("package_name", ""),
                            topActivity = item.optString("top_activity", ""),
                            visible = item.optBoolean("visible", true),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    override fun moveRootTaskToDisplay(taskId: Int, targetDisplayId: Int): PrivilegedOpResult =
        client.execute(
            context,
            PrivilegedRpcOp.MOVE_TASK_TO_DISPLAY,
            mapOf("task_id" to taskId.toString(), "target_display_id" to targetDisplayId.toString()),
        ).toOpResult()

    override fun movePackageTaskToDisplay(
        sourceDisplayId: Int,
        packageName: String,
        targetDisplayId: Int,
    ): PrivilegedOpResult =
        client.execute(
            context,
            PrivilegedRpcOp.MOVE_TASK_TO_DISPLAY,
            mapOf(
                "source_display_id" to sourceDisplayId.toString(),
                "package_name" to packageName,
                "target_display_id" to targetDisplayId.toString(),
            ),
        ).toOpResult()

    private fun PrivilegedRpcResponse.toOpResult(): PrivilegedOpResult = PrivilegedOpResult(
        ok = ok,
        code = code,
        message = message,
        outcomeUnknown = outcomeUnknown,
        executor = payload["executor"].orEmpty().ifBlank { "privileged_server" },
        extra = payload,
    )

    companion object {
        fun default(context: Context? = null): PrivilegedVirtualDisplayOps =
            NexoPrivilegedVirtualDisplayOps(context?.applicationContext, NexoPrivilegedServerClient.default())
    }
}
