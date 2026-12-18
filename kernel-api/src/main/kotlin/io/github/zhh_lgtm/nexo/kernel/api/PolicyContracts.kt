package io.github.zhh_lgtm.nexo.kernel.api

enum class ApprovalGrantScope(val wireValue: String) {
    ONCE("once"),
    FOR_THIS_RUN("for_this_run"),
    ;

    companion object {
        fun fromWireValue(value: String?): ApprovalGrantScope =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) || it.name.equals(value, ignoreCase = true) }
                ?: ONCE
    }
}

enum class PolicyOrigin(val wireValue: String) {
    LOCAL_USER("local_user"),
    PLUGIN_DRAFT_CONFIRMED("plugin_draft_confirmed"),
    PLUGIN_RUNTIME("plugin_runtime"),
    AUTOMATION_TASK("automation_task"),
    A2A_REMOTE("a2a_remote"),
    MCP_REMOTE("mcp_remote"),
    ;

    companion object {
        fun fromWireValue(value: String?): PolicyOrigin =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) || it.name.equals(value, ignoreCase = true) }
                ?: LOCAL_USER
    }
}

enum class PolicyRisk(val wireValue: String) {
    READ_ONLY("read_only"),
    STANDARD_WRITE("standard_write"),
    HIGH_RISK_IRREVERSIBLE("high_risk_irreversible"),
    EXTERNAL_EGRESS("external_egress"),
    ;

    companion object {
        fun fromWireValue(value: String?): PolicyRisk =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) || it.name.equals(value, ignoreCase = true) }
                ?: STANDARD_WRITE

        fun fromEffectClass(effect: EffectClass): PolicyRisk = when (effect) {
            EffectClass.READ -> READ_ONLY
            EffectClass.REVERSIBLE_WRITE,
            EffectClass.IDEMPOTENT_WRITE,
            EffectClass.NON_IDEMPOTENT_WRITE,
            EffectClass.GUI_ACTION -> STANDARD_WRITE
            EffectClass.DESTRUCTIVE,
            EffectClass.HIGH_RISK -> HIGH_RISK_IRREVERSIBLE
            EffectClass.EXTERNAL_SIDE_EFFECT -> EXTERNAL_EGRESS
        }
    }
}

enum class DataSensitivity(val wireValue: String) {
    NORMAL("normal"),
    PRIVATE_READ_ONLY("private_read_only"),
    ;

    companion object {
        fun fromWireValue(value: String?): DataSensitivity =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) || it.name.equals(value, ignoreCase = true) }
                ?: NORMAL
    }
}

enum class HardRedLine(val wireValue: String, val displayLabel: String) {
    FINANCIAL_TRANSACTION("financial_transaction", "资金与支付操作"),
    MASS_IRREVERSIBLE_DESTRUCTION("mass_irreversible_destruction", "大规模不可逆破坏"),
    UNSOLICITED_SOCIAL_MESSAGE("unsolicited_social_message", "未经请求的对外社交发送"),
    SENSITIVE_DATA_EXTERNAL_EGRESS("sensitive_data_external_egress", "高敏隐私数据外发"),
    ;

    companion object {
        fun fromWireValue(value: String?): HardRedLine? =
            if (value.isNullOrBlank()) null
            else entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) || it.name.equals(value, ignoreCase = true) }
    }
}

data class PolicyRequest(
    val origin: PolicyOrigin,
    val actionName: String,
    val risk: PolicyRisk,
    val effectClass: EffectClass = EffectClass.READ,
    val dataSensitivity: DataSensitivity = DataSensitivity.NORMAL,
    val runId: String? = null,
    val actorLabel: String = "",
    val target: String = "",
    val summary: String = "",
    val argumentsSummary: String = "",
    val targetPackage: String? = null,
    val buttonOrControlLabel: String? = null,
    val urlOrRecipient: String? = null,
    val protectedPackages: Set<String> = emptySet(),
    val explicitUserIntentText: String = "",
    val isProtectedRoot: Boolean = false,
    val isSelfPermissionElevation: Boolean = false,
    val isForbiddenPluginHost: Boolean = false,
    val pluginDeniedReason: String? = null,
    val pluginDeniedSettingsRoute: String? = null,
    val a2aPeerAllowed: Boolean = true,
    val a2aPeerId: String? = null,
    val runSessionGranted: Boolean = false,
    val hasLearnedUserPreference: Boolean = false,
    val hasPriorRefusalOrRevocation: Boolean = false,
    val isLocalOtpFormInjection: Boolean = false,
    val isUserSelectedLlmProvider: Boolean = false,
    val learnableScope: Boolean = true,
    val explicitRedLine: HardRedLine? = null,
    val extraTags: Set<String> = emptySet(),
) {
    init {
        require(actionName.isNotBlank()) { "PolicyRequest actionName must not be blank" }
    }
}

sealed interface PolicyDecision {
    data class Allow(
        val reasonCode: String,
        val auditTag: String,
    ) : PolicyDecision

    data class AskUser(
        val reasonCode: String,
        val title: String,
        val who: String,
        val what: String,
        val target: String,
        val reason: String,
        val redLine: HardRedLine? = null,
        val allowForThisRunOption: Boolean = false,
        val learnable: Boolean = false,
    ) : PolicyDecision

    data class Deny(
        val reasonCode: String,
        val message: String,
        val settingsRoute: String? = null,
    ) : PolicyDecision
}

enum class PendingApprovalStatus(val wireValue: String) {
    PENDING("PENDING"),
    APPROVED_ONCE("APPROVED_ONCE"),
    APPROVED_RUN("APPROVED_RUN"),
    REJECTED("REJECTED"),
    EXPIRED("EXPIRED"),
    CANCELLED("CANCELLED"),
    ;

    val isTerminal: Boolean get() = this != PENDING

    companion object {
        fun fromWireValue(value: String?): PendingApprovalStatus =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) || it.name.equals(value, ignoreCase = true) }
                ?: PENDING
    }
}

data class PendingApprovalItem(
    val approvalId: String,
    val runId: String,
    val toolName: String,
    val origin: PolicyOrigin,
    val risk: PolicyRisk,
    val status: PendingApprovalStatus,
    val title: String,
    val who: String,
    val what: String,
    val target: String,
    val reason: String,
    val redLine: HardRedLine? = null,
    val allowForThisRunOption: Boolean = false,
    val learnable: Boolean = false,
    val reasonCode: String = "",
    val toolCallId: String? = null,
    val argumentsDigest: String? = null,
    val scopeKey: String? = null,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val decidedAtMs: Long? = null,
    val grantScope: ApprovalGrantScope? = null,
    val resolutionNote: String? = null,
    val learningScopeJson: String? = null,
) {
    init {
        require(approvalId.isNotBlank()) { "approvalId must not be blank" }
        require(runId.isNotBlank()) { "runId must not be blank" }
        require(createdAtMs >= 0L) { "createdAtMs must be non-negative" }
        require(expiresAtMs >= createdAtMs) { "expiresAtMs must be >= createdAtMs" }
    }

    fun isExpiredAt(nowMs: Long): Boolean = status == PendingApprovalStatus.PENDING && nowMs >= expiresAtMs
}
