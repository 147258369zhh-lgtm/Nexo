package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.json.JSONObject

class MailCliBridgeHandler(
    private val accountsTool: String,
    private val inboxTool: String,
    private val runner: suspend (toolName: String, args: JSONObject) -> JSONObject,
) : CliBridgeHandler {
    override val namespace: String = "mail"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("mail", "accounts", "List configured Nexo mail accounts", EffectClass.READ),
        CliBridgeCommand(
            namespace = "mail",
            action = "inbox",
            summary = "Inspect inbox status for a configured Nexo mail account (PRIVATE_READ_ONLY; RL4 tracked)",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "accounts", "list" -> dispatch(accountsTool, JSONObject(), "MAIL_ACCOUNTS_FAILED")

        "inbox" -> {
            val accountId = (request.args["account_id"] ?: request.args["account"] ?: request.positional.firstOrNull().orEmpty()).trim()
            val args = JSONObject()
            if (accountId.isNotBlank()) args.put("account_id", accountId)
            dispatch(inboxTool, args, "MAIL_INBOX_FAILED")
        }

        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported mail action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun dispatch(toolName: String, args: JSONObject, errorCode: String): CliBridgeResponse = cliResult {
        val payload = runner(toolName, args)
        CliDeviceResponse.toCliResponse(payload, errorCode)
    }.getOrElse {
        CliBridgeResponse.error(errorCode, "Mail operation failed")
    }
}

class DriveCliBridgeHandler(
    private val statusTool: String,
    private val folderTool: String,
    private val runner: suspend (toolName: String, args: JSONObject) -> JSONObject,
) : CliBridgeHandler {
    override val namespace: String = "drive"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("drive", "status", "Inspect configured 115 / 123 cloud drive connection status", EffectClass.READ),
        CliBridgeCommand("drive", "list", "List files and folders in a configured 115 / 123 cloud drive", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "status" -> {
            val provider = (request.args["provider"] ?: request.positional.firstOrNull().orEmpty()).trim()
            val args = JSONObject()
            if (provider.isNotBlank()) args.put("provider", provider)
            dispatch(statusTool, args, "DRIVE_STATUS_FAILED")
        }

        "list" -> {
            val provider = (request.args["provider"] ?: request.positional.getOrNull(0).orEmpty()).trim()
            val folderId = (request.args["folder_id"] ?: request.args["folder-id"] ?: request.positional.getOrNull(1).orEmpty()).trim()
            val args = JSONObject()
            if (provider.isNotBlank()) args.put("provider", provider)
            if (folderId.isNotBlank()) args.put("folder_id", folderId)
            request.args["limit"]?.toIntOrNull()?.let { args.put("limit", it.coerceIn(1, 200)) }
            dispatch(folderTool, args, "DRIVE_LIST_FAILED")
        }

        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported drive action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun dispatch(toolName: String, args: JSONObject, errorCode: String): CliBridgeResponse = cliResult {
        val payload = runner(toolName, args)
        CliDeviceResponse.toCliResponse(payload, errorCode)
    }.getOrElse {
        CliBridgeResponse.error(errorCode, "Cloud drive operation failed")
    }
}
