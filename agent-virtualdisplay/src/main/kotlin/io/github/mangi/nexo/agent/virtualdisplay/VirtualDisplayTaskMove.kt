package io.github.mangi.nexo.agent.virtualdisplay

import android.app.TaskInfo
import android.view.Display
import java.lang.reflect.InvocationTargetException

enum class VirtualDisplayMoveResult { MOVED, UNAVAILABLE, UNCONFIRMED }

/** A relaunch is never proof of a move. Use the same exact task identity on both backends. */
object VirtualDisplayTaskMove {
    data class Result(val result: VirtualDisplayMoveResult, val taskId: Int = -1)
    data class Task(
        val id: Int,
        val displayId: Int,
        val packageName: String,
        val visible: Boolean = true,
        val focused: Boolean = false,
    )

    fun find(tasks: List<Task>, displayId: Int, packageName: String): Task? {
        if (displayId <= 0 || packageName.isBlank()) return null
        val onDisplay = tasks.filter { it.id > 0 && it.displayId == displayId }
        if (onDisplay.isEmpty()) return null
        val matchingPackage = onDisplay.filter { it.packageName == packageName }
        val pool = matchingPackage.ifEmpty { onDisplay }
        return pool.firstOrNull { it.focused && it.visible }
            ?: pool.firstOrNull { it.focused }
            ?: pool.firstOrNull { it.visible }
            ?: pool.first()
    }

    fun verified(task: Task, after: List<Task>): Boolean = after.any {
        it.id == task.id && it.displayId == Display.DEFAULT_DISPLAY && it.packageName == task.packageName
    }

    fun move(displayId: Int, packageName: String): Result {
        val unavailable = Result(VirtualDisplayMoveResult.UNAVAILABLE)
        val unconfirmed = Result(VirtualDisplayMoveResult.UNCONFIRMED)
        val service = runCatching { Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null) }
            .getOrNull() ?: return unavailable
        val methods = service.javaClass.methods
        val getTasks = listOf(4, 3, 1).firstNotNullOfOrNull { count ->
            methods.firstOrNull { it.name == "getTasks" && it.parameterCount == count }
        } ?: return unavailable
        val display = runCatching { TaskInfo::class.java.getField("displayId") }.getOrNull() ?: return unavailable
        val visibleField = runCatching { TaskInfo::class.java.getField("isVisible") }.getOrNull()
        val focusedField = runCatching { TaskInfo::class.java.getField("isFocused") }.getOrNull()
        fun read(): List<Task> {
            val tasks = when (getTasks.parameterCount) {
                4 -> getTasks.invoke(service, 50, false, false, Display.INVALID_DISPLAY)
                3 -> getTasks.invoke(service, 50, false, false)
                else -> getTasks.invoke(service, 50)
            } as? List<*> ?: return emptyList()
            return tasks.filterIsInstance<TaskInfo>().map { info ->
                Task(
                    id = info.taskId,
                    displayId = display.getInt(info),
                    packageName = (info.topActivity ?: info.baseActivity)?.packageName.orEmpty(),
                    visible = runCatching { visibleField?.getBoolean(info) }.getOrNull() ?: true,
                    focused = runCatching { focusedField?.getBoolean(info) }.getOrNull() ?: false,
                )
            }
        }
        val target = runCatching { find(read(), displayId, packageName) }.getOrNull() ?: return unavailable
        val method = methods.firstOrNull { it.name == "moveRootTaskToDisplay" && it.parameterCount == 2 } ?: return unavailable
        try { method.invoke(service, target.id, Display.DEFAULT_DISPLAY) }
        catch (e: InvocationTargetException) {
            return if (e.cause is SecurityException) unavailable else unconfirmed
        } catch (_: ReflectiveOperationException) { return unavailable }
        if (!runCatching { verified(target, read()) }.getOrDefault(false)) return unconfirmed
        runCatching { methods.firstOrNull { it.name == "setFocusedRootTask" && it.parameterCount == 1 }?.invoke(service, target.id) }
        return Result(VirtualDisplayMoveResult.MOVED, target.id)
    }
}
