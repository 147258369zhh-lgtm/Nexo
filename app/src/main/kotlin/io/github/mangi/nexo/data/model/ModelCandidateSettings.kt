package io.github.mangi.nexo.data.model

import io.github.zhh_lgtm.nexo.application.api.ModelCandidateBinding as ApiModelCandidateBinding
import io.github.zhh_lgtm.nexo.application.api.ModelCandidatePurpose as ApiModelCandidatePurpose
import io.github.zhh_lgtm.nexo.application.api.ModelCandidateSettings as ApiModelCandidateSettings

internal typealias ModelCandidatePurpose = ApiModelCandidatePurpose
internal typealias ModelCandidateBinding = ApiModelCandidateBinding
internal typealias ModelCandidateSettings = ApiModelCandidateSettings

/** Convert old opt-in pools once. Never enable a deliberately disabled pool or binding. */
internal fun migrateGlobalModelOrder(
    legacy: ModelCandidateSettings,
    primary: ModelCandidateBinding?,
    backup: ModelCandidateBinding?,
    automationEnabled: Boolean,
): ModelCandidateSettings {
    if (legacy.globalOrder) return legacy.normalized()
    return ModelCandidateSettings(
        globalOrder = true,
        candidates = buildList {
            primary?.let(::add)
            addAll(legacy.normalized().candidates.filter { binding ->
                binding.enabled && if (binding.purpose == ModelCandidatePurpose.AUTOMATION) {
                    automationEnabled
                } else {
                    legacy.enabled || (automationEnabled && binding.purpose == ModelCandidatePurpose.ALL)
                }
            }.sortedBy { it.priority })
            backup?.let(::add)
        },
    ).normalized()
}
