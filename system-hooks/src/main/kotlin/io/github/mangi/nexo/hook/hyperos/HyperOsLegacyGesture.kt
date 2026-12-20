package io.github.mangi.nexo.hook.hyperos

import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import io.github.mangi.nexo.core.HookRegistrar
import io.github.mangi.nexo.core.HookSupport
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.hook.HookCircuitGuards
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import java.util.WeakHashMap

internal object HyperOsLegacyGesture {
    fun install(hooks: HookRegistrar, loader: ClassLoader) {
        val type = HookSupport.findClassOrNull(loader, "com.miui.home.recents.NavStubView")
        val touch = type?.let { HookSupport.findMethod(it, "onTouchEvent", MotionEvent::class.java) }
        if (type == null || !View::class.java.isAssignableFrom(type) || touch?.declaringClass != type ||
            touch.returnType != Boolean::class.javaPrimitiveType
        ) {
            hooks.missing("hyperos.legacy-touch", "NavStubView.onTouchEvent", "HyperOS: 未找到旧版导航视图触摸入口")
            return
        }
        if (HookSupport.findField(type, "mCheckLongPress") != null) {
            hooks.skipped("hyperos.legacy-touch", "NavStubView.onTouchEvent", "HyperOS: 桌面已有长按检测但回调未知，保留原生手势")
            return
        }
        // View 回调在所属 UI 线程串行执行；弱键和值中的弱引用共同避免已销毁视图泄漏。
        val gestures = WeakHashMap<View, HyperOsLongPressGesture>()
        hooks.interceptGuarded(
            moduleId = HookModuleId.XIAOAI_TAKEOVER,
            id = "hyperos.legacy-touch",
            executable = touch,
            description = "NavStubView.onTouchEvent",
            guard = HookCircuitGuards.hyperOsGesture,
        ) { chain ->
            val view = chain.getThisObject() as View
            val event = chain.getArg(0) as MotionEvent
            val gesture = gestures.getOrPut(view) {
                HyperOsLongPressGesture(view, HyperOsSearchTrigger::isEnabled) { current ->
                    val started = HyperOsSearchTrigger.trigger(current.context, hooks.logger)
                    if (started) {
                        try {
                            current.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        } catch (exception: Exception) {
                            hooks.logger.warnThrottled("hyperos_haptic_failed") {
                                "HyperOS: 长按反馈失败，type=${exception.safeLogType()}"
                            }
                        }
                    }
                    started
                }
            }
            if (gesture.onTouch(event)) {
                val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                try {
                    chain.proceed(arrayOf<Any>(cancel))
                } finally {
                    cancel.recycle()
                }
            } else {
                val result = chain.proceed()
                if (result != true) gesture.cancel()
                result
            }
        } ?: return

        val prepare = HookSupport.findMethod(type, "startRecentsAnimationPre")
        if (prepare != null && prepare.returnType == Void.TYPE) {
            hooks.interceptGuarded(
                moduleId = HookModuleId.XIAOAI_TAKEOVER,
                id = "hyperos.legacy-recents",
                executable = prepare,
                description = "NavStubView.startRecentsAnimationPre",
                guard = HookCircuitGuards.hyperOsGesture,
            ) { chain ->
                if (HyperOsSearchTrigger.isEnabled() && gestures[chain.getThisObject()]?.pending == true) null
                else chain.proceed()
            }
        } else {
            hooks.skipped("hyperos.legacy-recents", "NavStubView.startRecentsAnimationPre", "HyperOS: 未提供最近任务预启动入口")
        }
    }
}
