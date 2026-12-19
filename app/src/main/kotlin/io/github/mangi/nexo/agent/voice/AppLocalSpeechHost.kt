package io.github.mangi.nexo.agent.voice

import android.content.Context
import io.github.mangi.nexo.BuildConfig
import io.github.mangi.nexo.agent.model.NexoLocalEngines
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord

internal object AppLocalSpeechHost : LocalSpeechHost {
    override val applicationVersion get() = "${BuildConfig.VERSION_NAME}/${BuildConfig.VERSION_CODE}"
    override val arbiter get() = NexoLocalEngines.arbiter

    override fun initialize(context: Context) {
        NexoLocalEngines.bindContext(context.applicationContext)
        LocalModelRepository.init(context)
    }

    override fun record(recordId: String) = LocalModelRepository.record(recordId)
    override fun artifactFile(context: Context, record: LocalModelRecord) = LocalModelRepository.artifactFile(context, record)
}
