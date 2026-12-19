package io.github.mangi.nexo.agent.overlay

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Agent 手势与状态胶囊的避让协调。
 *
 * 胶囊窗口可触摸，无障碍注入的手势与 Root `input` 事件都会被它截走；
 * 手势落在胶囊范围内时，先经由 [OverlayHost] 与宿主窗口让胶囊变为不可触摸并淡出，手势完成后再延迟恢复。
 * 恢复带去抖：连续的点击、滑动只在最后一次之后回来，胶囊不会随每一步上下闪动。
 */
object AgentOverlayClearance {

    /** 由持有胶囊窗口的服务或控制器实现；所有方法都在主线程调用。 */
    interface Host {
        /** 胶囊窗口在屏幕上的触摸范围（已含边缘余量）；窗口不存在时返回 null。 */
        fun capsuleTouchBounds(): Rect?

        /** 立即放行触摸并开始淡出动画。 */
        fun yieldCapsule()

        /** 恢复可触摸并淡入；需要取消已排队的恢复时由 [cancelRestore] 撤销。 */
        fun scheduleCapsuleRestore(delayMs: Long)

        fun cancelRestore()
    }

    @Volatile
    private var host: Host? = null

    @Volatile
    private var overlayHost: OverlayHost = OverlayHost.shared

    fun attach(host: Host, coordinator: OverlayHost = OverlayHost.shared) {
        this.host = host
        this.overlayHost = coordinator
    }

    fun detach(host: Host) {
        if (this.host === host) {
            overlayHost.setYielded(OverlaySurface.RUNNING_CAPSULE, false)
            this.host = null
            this.overlayHost = OverlayHost.shared
        }
    }

    /**
     * 在手势前后包裹避让。[area] 为手势覆盖的屏幕范围（点击为点，滑动为起止包围盒）。
     * 调用方在工具线程同步执行手势，这里会等待淡出过半再放行，让点击反馈出现在干净的画面上。
     */
    fun <T> around(area: Rect, gesture: () -> T): T {
        val current = host ?: return gesture()
        val coordinator = overlayHost
        if (Looper.myLooper() == Looper.getMainLooper()) return gesture()
        val yielded = CompletableFuture<Boolean>()
        current.post {
            val bounds = current.capsuleTouchBounds()
            val shouldYield = bounds != null && Rect.intersects(bounds, area)
            if (shouldYield) {
                current.cancelRestore()
                coordinator.setYielded(OverlaySurface.RUNNING_CAPSULE, true)
                current.yieldCapsule()
            }
            yielded.complete(shouldYield)
        }
        val didYield = try {
            yielded.get(MAX_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            false
        }
        // 触摸在 yieldCapsule 时已放行；稍等淡出让出视觉空间，避免手势指示与胶囊叠在一起。
        if (didYield) {
            try {
                Thread.sleep(FADE_HEAD_START_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return try {
            gesture()
        } finally {
            // 主线程按投递顺序执行：即使等待超时、避让晚于手势发生，这里的恢复也排在它之后。
            current.post {
                if (yielded.getNow(false)) {
                    current.scheduleCapsuleRestore(RESTORE_DELAY_MS)
                }
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun Host.post(block: () -> Unit) {
        mainHandler.post(block)
    }

    private const val MAX_WAIT_MS = 300L
    private const val FADE_HEAD_START_MS = 90L
    /** 动作后界面通常还会再被观察一次并紧跟下一步，留足间隔再回来以免来回闪动。 */
    private const val RESTORE_DELAY_MS = 900L
}
