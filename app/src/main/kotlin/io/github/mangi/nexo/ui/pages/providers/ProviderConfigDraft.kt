package io.github.mangi.nexo.ui.pages.providers

import androidx.compose.runtime.saveable.mapSaver
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.model.VertexEndpoint
import io.github.mangi.nexo.application.model.ProviderConfigDraft
import io.github.mangi.nexo.application.model.ProviderDraftIssue
import io.github.mangi.nexo.application.model.ProviderHeaderDraft
import io.github.mangi.nexo.application.model.validationError
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.ProviderAuthModes

/**
 * Retained for draft serialization unit tests; UI screens intentionally use `remember(initial.id)`
 * instead of `rememberSaveable` so plaintext API keys, custom headers, and unbounded system prompts
 * are never written to Android `savedInstanceState` Bundles.
 */
internal val ProviderConfigDraftSaver = mapSaver(
    save = { draft ->
        mapOf(
            "headers" to ArrayList(draft.headers.flatMap { listOf(it.id, it.header.name, it.header.value) }),
            "name" to draft.name,
            "baseUrl" to draft.baseUrl,
            "vertexProject" to draft.vertexProject,
            "vertexLocation" to draft.vertexLocation,
            "apiKey" to draft.apiKey,
            "authMode" to draft.authMode,
            "allowInsecureHttp" to draft.allowInsecureHttp,
            "systemPrompt" to draft.systemPrompt,
            "isEnabled" to draft.isEnabled,
            "endpointMode" to draft.endpointMode,
            "hostedWebSearchEnabled" to draft.hostedWebSearchEnabled,
            "anthropicVersion" to draft.anthropicVersion,
        )
    },
    restore = { state ->
        ProviderConfigDraft(
            headers = (state["headers"] as? List<*>)?.chunked(3)?.map {
                ProviderHeaderDraft(it[0] as String, CustomHeader(it[1] as String, it[2] as String))
            }.orEmpty(),
            name = state.getValue("name") as String,
            baseUrl = state.getValue("baseUrl") as String,
            vertexProject = state["vertexProject"] as? String ?: "",
            vertexLocation = state["vertexLocation"] as? String ?: VertexEndpoint.DEFAULT_LOCATION,
            apiKey = state.getValue("apiKey") as String,
            authMode = state["authMode"] as? String ?: ProviderAuthModes.API_KEY,
            allowInsecureHttp = state["allowInsecureHttp"] as? Boolean ?: false,
            systemPrompt = state.getValue("systemPrompt") as String,
            isEnabled = state.getValue("isEnabled") as Boolean,
            endpointMode = state.getValue("endpointMode") as String,
            hostedWebSearchEnabled = state.getValue("hostedWebSearchEnabled") as Boolean,
            anthropicVersion = state.getValue("anthropicVersion") as String,
        )
    },
)

internal fun validateProviderDraft(context: android.content.Context, draft: ProviderConfigDraft): String? =
    draft.validationError { issue ->
        context.getString(
            when (issue) {
                ProviderDraftIssue.EMPTY_NAME -> R.string.page_name_cannot_be_empty_ca8984
                ProviderDraftIssue.INVALID_URL -> R.string.page_base_url_must_be_a_valid_http_s_address_0e7d58
                ProviderDraftIssue.MAGPIE_HTTPS -> R.string.provider_magpie_https_required
                ProviderDraftIssue.MAGPIE_KEY -> R.string.provider_magpie_key_required
                ProviderDraftIssue.MAGPIE_FIELDS -> R.string.provider_magpie_no_custom_fields
            },
        )
    }
