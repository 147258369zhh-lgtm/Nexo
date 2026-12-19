package io.github.mangi.nexo.agent.voice

import android.content.Context
import io.github.mangi.nexo.agent.model.LocalEngineSlotArbiter
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord
import java.io.File

/** The host owns the installed-model catalog and the process-wide engine arbiter. */
interface LocalSpeechHost {
    val applicationVersion: String
    val arbiter: LocalEngineSlotArbiter
    fun initialize(context: Context)
    fun record(recordId: String): LocalModelRecord?
    fun artifactFile(context: Context, record: LocalModelRecord): File
}
