package io.github.mangi.nexo.agent.control

import android.content.Context
import org.json.JSONObject

enum class NexoControlDanger {
    SAFE,
    WRITE,
    CONFIRM,
}

data class NexoControlCapabilityInfo(
    val id: String,
    val title: String,
    val category: String,
    val summary: String,
    val danger: NexoControlDanger,
    val parameters: JSONObject,
    val canRead: Boolean,
)

/** One invocation only. The snapshot used for PENDING also supplies the conditional write's version. */
class PreparedControlMutation(
    val before: JSONObject,
    val commit: suspend () -> ControlCommit,
)

class ControlCommit(val result: JSONObject, val after: JSONObject)

/** Provider contract for feature modules that own app-shell capabilities. */
data class NexoControlRegistration(
    val info: NexoControlCapabilityInfo,
    val read: (suspend (Context) -> JSONObject)? = null,
    val snapshot: (suspend (Context, JSONObject) -> JSONObject)? = null,
    val rollback: (suspend (Context, JSONObject) -> JSONObject)? = null,
    val prepare: (suspend (parameters: JSONObject, restore: JSONObject?) -> PreparedControlMutation)? = null,
    val execute: suspend (Context, JSONObject) -> JSONObject = { _, parameters ->
        checkNotNull(prepare)(parameters, null).commit().result
    },
) {
    internal val reversible: Boolean get() = rollback != null || prepare != null
}

interface NexoControlProvider {
    val providerId: String

    fun capabilities(): List<NexoControlRegistration>
}

fun MutableList<NexoControlRegistration>.registerReadOnly(
    id: String,
    title: String,
    category: String,
    summary: String,
    read: suspend (Context) -> JSONObject,
) {
    add(
        NexoControlRegistration(
            info = NexoControlCapabilityInfo(
                id = id,
                title = title,
                category = category,
                summary = summary,
                danger = NexoControlDanger.SAFE,
                parameters = JSONObject(),
                canRead = true,
            ),
            read = read,
            execute = { _, _ ->
                throw NexoControlException("CAPABILITY_READ_ONLY", "${title}只能读取")
            },
        ),
    )
}
