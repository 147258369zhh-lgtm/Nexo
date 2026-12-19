package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.device.RootShellDeviceController
import java.util.Locale

/** Resolves explicitly declared model coordinates against the current display/observation. */
internal object AgentCoordinateMapper {
    private const val NORMALIZED_MAX = 999

    fun center(
        first: RootShellDeviceController.ScreenPoint,
        second: RootShellDeviceController.ScreenPoint,
    ): RootShellDeviceController.ScreenPoint =
        RootShellDeviceController.ScreenPoint(
            x = ((first.x.toLong() + second.x.toLong()) / 2L).toInt(),
            y = ((first.y.toLong() + second.y.toLong()) / 2L).toInt(),
        )

    fun map(
        x: Int,
        y: Int,
        coordinateSpace: String,
        observedSpace: RootShellDeviceController.CoordinateSpace?,
        screenDimensions: () -> Pair<Int, Int>,
    ): RootShellDeviceController.ScreenPoint {
        val requestedSpace = coordinateSpace.trim().lowercase(Locale.ROOT)
        if (requestedSpace.isBlank()) {
            throw InvalidToolArgumentException(
                "缺少 coordinate_space：看截图定位用 normalized（0–999），坐标来自 ui_nodes 用 screen",
            )
        }
        if (requestedSpace == "normalized") {
            if (x !in 0..NORMALIZED_MAX || y !in 0..NORMALIZED_MAX) {
                throw InvalidToolArgumentException("normalized 坐标必须在 0–$NORMALIZED_MAX 之间：($x,$y)")
            }
            val (width, height) = observedSpace?.let { it.screenWidth to it.screenHeight } ?: screenDimensions()
            if (width <= 0 || height <= 0) {
                throw InvalidToolArgumentException("屏幕尺寸无效：${width}x$height")
            }
            return RootShellDeviceController.ScreenPoint(
                x = (x.toLong() * (width - 1) / NORMALIZED_MAX).toInt(),
                y = (y.toLong() * (height - 1) / NORMALIZED_MAX).toInt(),
            )
        }
        if (requestedSpace == "screen") {
            val (width, height) = observedSpace?.let { it.screenWidth to it.screenHeight } ?: screenDimensions()
            if (x !in 0 until width || y !in 0 until height) {
                throw InvalidToolArgumentException("屏幕坐标超出范围：($x,$y) not in ${width}x$height")
            }
            return RootShellDeviceController.ScreenPoint(x, y)
        }
        if (requestedSpace != "screenshot") {
            throw InvalidToolArgumentException("coordinate_space 只能是 normalized、screen 或 screenshot")
        }
        if (observedSpace == null) {
            throw InvalidToolArgumentException(
                "最近一次观察没有附图，没有 screenshot 坐标系；看截图定位请用 normalized，或先带截图重新观察",
            )
        }
        val point = runCatching { observedSpace.fromScreenshot(x, y) }
            .getOrElse { throwable ->
                throw InvalidToolArgumentException(throwable.message ?: "截图坐标超出范围")
            }
        return RootShellDeviceController.ScreenPoint(point.x, point.y)
    }
}
