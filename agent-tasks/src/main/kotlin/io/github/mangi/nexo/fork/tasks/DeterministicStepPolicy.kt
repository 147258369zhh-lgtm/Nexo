package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.json.JSONObject

internal object DeterministicStepPolicy {
    fun request(
        command: io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand?,
        step: WorkflowStep,
        runId: String,
        explicitUserIntentText: String,
        protectedPackages: Set<String>,
    ): PolicyRequest {
        val args = parseArgs(step.actionArgsJson)
        val (actionName, effect, risk, sensitivity, target) = when (step.kind) {
            WorkflowStepKind.CLI -> {
                val cmd = command
                val eff = cmd?.effectClass ?: inferEffectFromAction(step.cliAction)
                val r = cmd?.policyRisk ?: PolicyRisk.fromEffectClass(eff)
                val sens = cmd?.dataSensitivity ?: DataSensitivity.NORMAL
                StepPolicyMeta(
                    actionName = "cli:${step.cliNamespace}.${step.cliAction}",
                    effect = eff,
                    risk = r,
                    sensitivity = sens,
                    target = "${step.cliNamespace}.${step.cliAction}",
                )
            }
            WorkflowStepKind.CAPABILITY -> {
                val action = step.cliAction.ifBlank { "invoke" }
                val eff = inferCapabilityEffect(step.capabilityId, action)
                StepPolicyMeta(
                    actionName = "capability:${step.capabilityId}:$action",
                    effect = eff,
                    risk = PolicyRisk.fromEffectClass(eff),
                    sensitivity = inferDataSensitivity(args),
                    target = step.capabilityId,
                )
            }
            WorkflowStepKind.PLUGIN2 -> {
                val eff = inferEffectFromAction(step.cliAction)
                StepPolicyMeta(
                    actionName = "plugin2:${step.pluginId}.${step.cliAction}",
                    effect = eff,
                    risk = PolicyRisk.fromEffectClass(eff),
                    sensitivity = inferDataSensitivity(args),
                    target = "${step.pluginId}.${step.cliAction}",
                )
            }
            WorkflowStepKind.NOTIFY -> StepPolicyMeta(
                actionName = "automation_notify",
                effect = EffectClass.READ,
                risk = PolicyRisk.READ_ONLY,
                sensitivity = DataSensitivity.NORMAL,
                target = step.title.ifBlank { "local_notification" },
            )
            else -> StepPolicyMeta(
                actionName = step.kind.name.lowercase(),
                effect = EffectClass.NON_IDEMPOTENT_WRITE,
                risk = PolicyRisk.STANDARD_WRITE,
                sensitivity = DataSensitivity.NORMAL,
                target = step.id,
            )
        }
        val extraTags = buildSet {
            if (args.optBoolean("socialSend", false) ||
                step.capabilityId.contains("mail", ignoreCase = true) && step.cliAction.equals("send", ignoreCase = true) ||
                step.capabilityId.contains("social", ignoreCase = true)
            ) {
                add("social_send")
            }
            if (args.optBoolean("financial", false)) {
                add("financial_ui")
                add("payment_submit")
            }
        }
        val targetPackage = args.optString("packageName")
            .ifBlank { args.optString("targetPackage") }
            .ifBlank { args.optString("package") }
            .takeIf(String::isNotBlank)
            ?: if ("social_send" in extraTags) MAIL_POLICY_PACKAGE else null
        val urlOrRecipient = args.optString("url")
            .ifBlank { args.optString("recipient") }
            .ifBlank { args.optString("to") }
            .ifBlank { args.optString("endpoint") }
            .takeIf(String::isNotBlank)
        val buttonLabel = args.optString("buttonLabel")
            .ifBlank { args.optString("controlLabel") }
            .takeIf(String::isNotBlank)
        return PolicyRequest(
            origin = PolicyOrigin.AUTOMATION_TASK,
            actionName = actionName,
            risk = risk,
            effectClass = effect,
            dataSensitivity = sensitivity,
            runId = runId,
            actorLabel = "后台确定性自动化步骤（${step.title}）",
            target = target,
            summary = step.title.ifBlank { actionName },
            argumentsSummary = args.toString().take(1_000),
            targetPackage = targetPackage,
            buttonOrControlLabel = buttonLabel,
            urlOrRecipient = urlOrRecipient,
            protectedPackages = protectedPackages,
            explicitUserIntentText = explicitUserIntentText,
            isProtectedRoot = args.optBoolean("root", false),
            extraTags = extraTags,
        )
    }

    fun parseArgs(raw: String): JSONObject {
        if (raw.isBlank()) return JSONObject()
        val tokens = org.json.JSONTokener(raw)
        val args = tokens.nextValue() as? JSONObject ?: throw org.json.JSONException("Invalid step arguments")
        if ('\u0000' in raw || tokens.nextClean() != '\u0000') throw org.json.JSONException("Trailing step arguments")
        return args
    }

    private fun inferEffectFromAction(action: String): EffectClass {
        val lower = action.trim().lowercase()
        return when {
            lower in READ_ACTIONS -> EffectClass.READ
            lower in DESTRUCTIVE_ACTIONS -> EffectClass.DESTRUCTIVE
            lower in EXTERNAL_ACTIONS -> EffectClass.EXTERNAL_SIDE_EFFECT
            else -> EffectClass.NON_IDEMPOTENT_WRITE
        }
    }

    private fun inferCapabilityEffect(capabilityId: String, action: String): EffectClass {
        val lowerAction = action.trim().lowercase()
        if (lowerAction in READ_ACTIONS) return EffectClass.READ
        val lowerCap = capabilityId.lowercase()
        if (lowerCap.startsWith("mail:") || lowerCap.startsWith("openapi:") || lowerCap.startsWith("mcp:")) {
            return EffectClass.EXTERNAL_SIDE_EFFECT
        }
        return inferEffectFromAction(lowerAction)
    }

    private fun inferDataSensitivity(args: JSONObject): DataSensitivity {
        val sensitivity = args.optString("dataSensitivity").trim()
        if (sensitivity.equals(DataSensitivity.PRIVATE_READ_ONLY.wireValue, ignoreCase = true) ||
            args.optBoolean("containsSensitiveData", false)
        ) {
            return DataSensitivity.PRIVATE_READ_ONLY
        }
        return DataSensitivity.NORMAL
    }

    private data class StepPolicyMeta(
        val actionName: String,
        val effect: EffectClass,
        val risk: PolicyRisk,
        val sensitivity: DataSensitivity,
        val target: String,
    )

    private const val MAIL_POLICY_PACKAGE = "com.android.email"
    private val READ_ACTIONS = setOf("list", "status", "get", "read", "inspect", "search", "bus", "query", "info")
    private val DESTRUCTIVE_ACTIONS = setOf("delete", "remove", "wipe", "uninstall", "format", "purge", "clear_all")
    private val EXTERNAL_ACTIONS = setOf("send", "post", "publish", "upload", "webhook", "transfer", "pay")
}
