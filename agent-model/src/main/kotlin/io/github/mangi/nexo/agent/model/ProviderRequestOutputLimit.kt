package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.ProviderAuthModes
import org.json.JSONObject

// ChatGPT reserves output on its server and rejects the context-derived cap.
val ProviderRequest.providerContextOutputCeiling: Int?
    get() = contextOutputTokenCeiling.takeUnless { config.authMode == ProviderAuthModes.OPENAI_CHATGPT }

fun ProviderBudgetOutputLimit.apply(body: JSONObject, request: ProviderRequest, endpoint: EndpointKind): JSONObject =
    apply(body, request.effectiveConfig.model, request.budgetOutputTokenCeiling, request.providerContextOutputCeiling, endpoint)
