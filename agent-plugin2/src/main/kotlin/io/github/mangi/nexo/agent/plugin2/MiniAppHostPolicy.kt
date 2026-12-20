package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import org.json.JSONObject

interface MiniAppHostPolicy {
    suspend fun checkAndEnforce(
        context: Context,
        pluginId: String,
        appName: String,
        method: String,
        capability: String?,
        params: JSONObject,
        permissionGranted: Boolean,
        permissionDeclared: Boolean,
        permissionMode: AgentPermissionMode? = null,
        trustTier: PluginTrustTier = PluginTrustTier.THIRD_PARTY_IMPORTED,
        runSessionGranted: Boolean = false,
        dataSensitivityOverride: DataSensitivity? = null,
    ): PolicyDecision
}
