package io.github.mangi.nexo.agent.tool

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

internal class ScreenOcrClaims(
    private val publishedObservation: AtomicReference<PublishedObservation>,
    private val accessibilityDisconnectCount: () -> Int,
    private val isObservationDisplayCurrent: (PublishedObservation) -> Boolean,
) {
    fun <T> claim(
        request: JSONObject,
        generation: Long,
        expectedToken: Any?,
        consume: Boolean,
        result: (PublishedObservation, String?) -> T,
    ): T {
        val current = publishedObservation.get()
        currentScreenOcrError(request, generation, current)?.let { return result(current, it) }
        if ((expectedToken != null && current !== expectedToken) ||
            (consume && !publishedObservation.compareAndSet(
                current,
                current.copy(screenshot = null, observedAtElapsedRealtime = 0L),
            ))
        ) {
            return result(current, errorResult("NO_OBSERVATION", "屏幕观察已变化，请重新观察屏幕后再识别"))
        }
        return result(current, null)
    }

    private fun currentScreenOcrError(args: JSONObject, generation: Long, published: PublishedObservation): String? {
        val currentDisconnectCount = accessibilityDisconnectCount()
        if (published.generation != generation || published.disconnectCount != currentDisconnectCount) {
            publishedObservation.compareAndSet(published, PublishedObservation())
            return errorResult("NO_OBSERVATION", "手机操作权已变化，请重新观察屏幕后再识别")
        }
        if (!isObservationDisplayCurrent(published)) {
            publishedObservation.compareAndSet(published, PublishedObservation())
            return errorResult("NO_OBSERVATION", "屏幕观察已因用户接管或显示变化失效，请重新观察")
        }

        val elementId = published.elements?.id
        val state = AgentScreenObservationPolicy.validateCloudOcr(
            currentId = elementId,
            requestedId = args.optString("observation_id").trim(),
            hasScreenshot = published.screenshot != null,
            observedAtElapsedRealtime = published.observedAtElapsedRealtime,
            nowElapsedRealtime = SystemClock.elapsedRealtime(),
        )
        return when (state) {
            null -> null
            "NO_OBSERVATION" -> errorResult("NO_OBSERVATION", "请先调用 observe_screen 获取带 observation_id 的屏幕观察")
            "OBSERVATION_ID_REQUIRED" -> errorResult(
                state,
                "当前屏幕 OCR 必须携带最近一次 observe_screen 返回的 observation_id",
            )
            "STALE_OBSERVATION" -> errorResult(state, "observation_id 已过期或与最近观察不一致，请重新观察屏幕")
            "SCREENSHOT_REQUIRED" -> errorResult(
                state,
                "最近一次观察没有可用截图，请先调用 observe_screen(include_screenshot=true)",
            )
            else -> errorResult("NO_OBSERVATION", "屏幕观察状态无效，请重新观察")
        }
    }

    private fun errorResult(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .toString()
}

fun validateCloudDocumentScreenInput(args: JSONObject) {
    val inputSource = args.optString("input_source")
    if (inputSource.isBlank()) {
        if (args.has("observation_id")) throw InvalidToolArgumentException(
            "observation_id 仅能与 input_source=current_screen 一起用于当前屏幕 OCR",
        )
        return
    }
    if (args.optString("operation") != "ocr" || inputSource != "current_screen") {
        throw InvalidToolArgumentException("input_source=current_screen 仅支持 OCR 操作")
    }
    if (args.has("file")) throw InvalidToolArgumentException(
        "当前屏幕 OCR 使用最近观察截图，不得同时指定 file",
    )
    if (!args.optString("request_id").matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{7,127}"))) {
        throw InvalidToolArgumentException("当前屏幕 OCR 必须提供 8–128 位 request_id")
    }
}

fun isCurrentScreenOcr(name: String, args: JSONObject): Boolean =
    name == "cloud_document" && args.optString("operation") == "ocr" &&
        args.optString("input_source") == "current_screen"
