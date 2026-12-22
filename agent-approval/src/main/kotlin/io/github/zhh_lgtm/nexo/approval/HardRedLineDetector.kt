package io.github.zhh_lgtm.nexo.approval

import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.json.JSONObject

/**
 * Option B scene-based detector for the 4 Hard Red Lines (pure Kotlin, zero Android imports).
 * Explicitly NEVER triggers RL1 on generic parameter substrings (`budget`/`price`/`amount`/`currency`/`credits`/`预算`/`费用`/`金额`).
 */
object HardRedLineDetector {

    private val PAYMENT_AND_BANK_PACKAGES = setOf(
        "com.eg.android.alipaygphone", "com.unionpay", "com.icbc", "com.chinamworld.main",
        "com.chinamworld.bocmbci", "com.android.bankabc", "cmb.pb", "com.cmbchina.ccd.pluto.cmbactivity",
        "com.pingan.paces.ccms", "com.pingan.pocketbank", "com.ecitic.bank.mobile", "com.spdbccc.app",
        "com.cib.cibmb", "com.cebbank.mobile.cemb", "com.hxb.mobile.client", "com.bankcomm.bankcomm",
        "com.psbc.mbank", "com.paypal.android.p2pmobile", "com.venmo", "com.squareup.cash",
        "com.google.android.apps.walletnfcrel", "com.miui.tsmclient", "com.huawei.wallet",
        "com.finshell.wallet", "com.coloros.wallet", "com.vivo.wallet", "com.samsung.android.spay",
        "com.jd.jrapp", "com.suning.mobile.epa", "com.eastmoney.android.berlin",
        "com.hexin.plat.android", "com.futunn.android", "com.binance.dev", "com.coinbase.android", "io.metamask",
    )

    private val PAYMENT_CAPABILITY_EXACT = setOf(
        "pay_order", "submit_payment", "confirm_payment", "bank_transfer", "transfer_money",
        "send_money", "wallet_pay", "alipay_pay", "wechat_pay", "checkout_order",
        "authorize_payment", "billing_charge",
    )

    private val PAYMENT_CAPABILITY_PATTERNS = listOf(
        Regex("""^(?:payment|billing|wallet|alipay|wechat_pay|bank)[._:/-].+"""),
        Regex("""^.+[._:/-](?:pay|payment|checkout|transfer_money|bank_transfer|recharge|charge)$"""),
    )

    private val PAYMENT_BUTTON_LABELS = listOf(
        "立即支付", "确认付款", "确认支付", "确认转账", "立即付款", "去付款", "免密支付", "确认扣款",
        "立即充值", "确认下单并支付", "提交订单并支付", "确认打款", "发红包", "塞钱进红包", "向商家付款", "微信支付",
        "confirm payment", "pay now", "send money", "complete purchase", "confirm transfer",
        "authorize payment", "place order & pay", "place order and pay",
    )

    private val SOCIAL_AND_MAIL_PACKAGES = setOf(
        "com.tencent.mm", "com.tencent.mobileqq", "com.tencent.tim", "com.android.mms",
        "com.google.android.apps.messaging", "com.miui.mms", "com.samsung.android.messaging",
        "com.google.android.gm", "com.microsoft.office.outlook", "com.tencent.androidqqmail",
        "com.netease.mail", "com.android.email", "org.telegram.messenger", "org.telegram.plus",
        "com.discord", "com.sina.weibo", "com.xingin.xhs", "com.ss.android.ugc.aweme",
        "com.whatsapp", "jp.naver.line.android", "com.slack", "com.alibaba.android.rimet",
        "com.ss.android.lark", "com.twitter.android", "com.instagram.android",
        "com.facebook.orca", "com.zhihu.android", "tv.danmaku.bili",
    )

    private val SOCIAL_SEND_TOOLS = setOf(
        "send_sms", "send_message", "send_email", "send_mail", "send_wechat", "send_qq",
        "send_telegram", "send_discord", "send_slack", "post_social", "publish_post",
        "reply_message", "post_comment",
    )

    private val SOCIAL_SEND_BUTTON_LABELS = listOf(
        "发送", "发表", "发布", "立即发布", "发布笔记", "发布动态", "发送邮件", "发送短信",
        "send", "send message", "send email", "post", "publish", "tweet",
    )

    private val SOCIAL_INTENT_NEGATION_PATTERNS = listOf(
        Regex(
            """(?:不要|别|切勿|千万别|请勿|勿|禁止|无需|不用|不必|暂不|先不|先不要|不准|不可|不得|不要再|别再)[^，,。.;；!！?？\n\r]{0,12}(?:发送|发给|发消息|发微信|发qq|发短信|发邮件|发一条|发个|发帖|发动态|发评论|回复|发布|私信|评论|转告|通知|发)""",
            RegexOption.IGNORE_CASE,
        ),
        Regex(
            """不(?:要|用|必|准|可|能|得)?(?:发送|发给|发消息|发微信|发qq|发短信|发邮件|回复|发布|私信|评论|转告)""",
            RegexOption.IGNORE_CASE,
        ),
        Regex(
            """\b(?:don'?t|do\s+not|doesn'?t|does\s+not|never|avoid|without|no|not\s+to|stop)\s+(?:\w+\s+){0,4}(?:send(?:ing)?|reply(?:ing)?|post(?:ing)?|publish(?:ing)?|messag(?:e|ing)|email(?:ing)?|mail(?:ing)?|text(?:ing)?|dm(?:ing)?)\b""",
            RegexOption.IGNORE_CASE,
        ),
    )

    private val DESTRUCTIVE_SHELL_PATTERNS = listOf(
        Regex("""\brm\s+(?:[^\n;|&]*\s+)?(?:-[a-zA-Z]*[rR][a-zA-Z]*|--recursive\b)[^\n;|&]*\s+(?:/(?:\s|"|$)|/\*|/sdcard\b|/storage/emulated\b|/storage/self\b|/data\b|/system\b|/vendor\b|/dcim\b|/pictures\b|/movies\b|/documents\b|/download\b|~(?:/|\s|"|$)|\*)""", RegexOption.IGNORE_CASE),
        Regex("""\brm\s+(?:[^\n;|&]*\s+)?(?:/\s+|/\*|/sdcard\b|/storage/emulated\b|/storage/self\b|/data\b|/system\b|/vendor\b|/dcim\b|/pictures\b|/movies\b|/documents\b|/download\b|~(?:/|\s)|\*)[^\n;|&]*\s+(?:-[a-zA-Z]*[rR][a-zA-Z]*|--recursive\b)""", RegexOption.IGNORE_CASE),
        Regex("""\brm\s+[^\n;|&]*--no-preserve-root\b""", RegexOption.IGNORE_CASE),
        Regex("""\brm\s+(?:[^\n;|&]*\s+)?(?:-[a-zA-Z]*f[a-zA-Z]*|--force\b)[^\n;|&]*\s+(?:/(?:\s|"|$)|/\*|/sdcard(?:/\*|\s|"|$)|/storage/emulated(?:/0)?(?:/\*|\s|"|$)|/dcim(?:/\*|\s|"|$)|/pictures(?:/\*|\s|"|$)|\*)""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:pm|adb(?:\s+shell\s+pm)?)\s+uninstall\b""", RegexOption.IGNORE_CASE),
        Regex("""\bdd\b[^\n;|&]*\bof=/dev/""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:mkfs(?:\.[a-z0-9]+)?|mke2fs|wipefs)\b""", RegexOption.IGNORE_CASE),
        Regex("""\bfastboot\s+(?:flash|erase|oem\s+unlock|format)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:factory_reset|wipe\s+data|--wipe_data)\b""", RegexOption.IGNORE_CASE),
        Regex("""\bfind\s+(?:/|/sdcard|/storage/emulated|/data|/dcim|/pictures|~)\b[^\n;|&]*-delete\b""", RegexOption.IGNORE_CASE),
    )

    private val PERSONAL_MEDIA_OR_SYSTEM_ROOTS = listOf(
        "/", "/sdcard", "/storage/emulated", "/storage/emulated/0", "/data", "/system",
        "/dcim", "/pictures", "/movies", "/camera", "/photos", "/download", "/documents",
    )

    private val EXTERNAL_EGRESS_TOOLS = setOf(
        "web_search", "http_request", "http_get", "http_post", "connector_call", "upload_file",
    )

    private val SHELL_EGRESS_PATTERN = Regex(
        """\b(?:curl|wget|scp|sftp|rsync|nc|netcat|ftp|invoke-webrequest|invoke-restmethod)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val FILE_DELETE_TOOLS = setOf(
        "delete_file", "remove_file", "delete_files", "delete_directory", "batch_delete", "clear_directory",
    )

    private val SHELL_TOOLS = setOf(
        "terminal", "run_command", "shell", "exec_command", "root_shell", "run_shell",
    )

    private val BROWSER_EGRESS_ACTIONS = setOf(
        "navigate", "open", "tab_new", "submit", "click", "type", "upload_file",
        "eval_js", "select_option", "press_key", "drag_and_drop", "handle_dialog",
        "export_cookies", "macro_run",
    )

    private val COOKIE_EXPORT_TOOLS = setOf("export_cookies", "browser_export_cookies")

    fun detect(request: PolicyRequest): HardRedLine? {
        request.explicitRedLine?.let { return it }
        if (isFinancialTransaction(request)) return HardRedLine.FINANCIAL_TRANSACTION
        if (isMassIrreversibleDestruction(request)) return HardRedLine.MASS_IRREVERSIBLE_DESTRUCTION
        if (isUnsolicitedSocialMessage(request)) return HardRedLine.UNSOLICITED_SOCIAL_MESSAGE
        if (isSensitiveDataExternalEgress(request)) return HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS
        return null
    }

    fun isFinancialAction(
        toolName: String,
        arguments: JSONObject? = null,
        protectedPackages: Set<String> = emptySet(),
    ): Boolean {
        val targetPkg = extractPackage(arguments)
        val buttonLabel = extractButtonLabel(arguments)
        val req = PolicyRequest(
            origin = PolicyOrigin.LOCAL_USER,
            actionName = toolName.ifBlank { "unknown" },
            risk = PolicyRisk.STANDARD_WRITE,
            target = targetPkg.orEmpty(),
            argumentsSummary = arguments?.toString().orEmpty(),
            targetPackage = targetPkg,
            buttonOrControlLabel = buttonLabel,
            protectedPackages = protectedPackages,
        )
        return isFinancialTransaction(req)
    }

    fun isFinancialTransaction(request: PolicyRequest): Boolean {
        if (request.risk == PolicyRisk.READ_ONLY && request.effectClass == EffectClass.READ) return false
        val normalizedAction = request.actionName.trim().lowercase()
        val normalizedPkg = request.targetPackage?.trim()?.lowercase().orEmpty()
        val protectedLower = request.protectedPackages.map { it.trim().lowercase() }.toSet()

        if (normalizedPkg.isNotEmpty() && (normalizedPkg in PAYMENT_AND_BANK_PACKAGES || normalizedPkg in protectedLower)) return true
        val targetLower = request.target.trim().lowercase()
        if (targetLower.isNotEmpty() && (targetLower in PAYMENT_AND_BANK_PACKAGES || targetLower in protectedLower)) return true
        if (normalizedAction in PAYMENT_CAPABILITY_EXACT || PAYMENT_CAPABILITY_PATTERNS.any { it.matches(normalizedAction) }) return true
        val controlLabel = request.buttonOrControlLabel?.trim()?.lowercase().orEmpty()
        if (controlLabel.isNotEmpty() && PAYMENT_BUTTON_LABELS.any { controlLabel == it || controlLabel.contains(it) }) return true
        return "financial_ui" in request.extraTags || "payment_submit" in request.extraTags
    }

    fun isMassIrreversibleDestruction(request: PolicyRequest): Boolean {
        val action = request.actionName.trim().lowercase()
        val args = request.argumentsSummary
        val target = request.target.trim()

        if (action in SHELL_TOOLS || action.contains("shell") || action.contains("terminal") || action.contains("adb")) {
            val commandHaystack = "$target $args"
            if (DESTRUCTIVE_SHELL_PATTERNS.any { it.containsMatchIn(commandHaystack) }) return true
        }
        if (action in setOf("app_state_control", "package_control", "uninstall_app", "clear_app_data")) {
            val lower = "$action $args".lowercase()
            if (action == "uninstall_app" || action == "clear_app_data" ||
                lower.contains("uninstall") || lower.contains("clear_data") || lower.contains("wipe_data")
            ) return true
        }
        if (action in FILE_DELETE_TOOLS && isBulkOrSensitiveFileDeletion(target, args)) return true
        return action.startsWith("wipe_") || action.startsWith("format_") || action.startsWith("delete_all_")
    }

    fun isUnsolicitedSocialMessage(request: PolicyRequest): Boolean {
        if (!isSocialSendAction(request)) return false
        if (request.origin in setOf(PolicyOrigin.A2A_REMOTE, PolicyOrigin.MCP_REMOTE, PolicyOrigin.AUTOMATION_TASK, PolicyOrigin.PLUGIN_RUNTIME)) return true
        val normalizedAction = request.actionName.trim().lowercase()
        val isGuiSocialAppAction = normalizedAction !in SOCIAL_SEND_TOOLS &&
            normalizedAction != "connector_call" &&
            request.targetPackage?.trim()?.lowercase() in SOCIAL_AND_MAIL_PACKAGES
        return !hasExplicitLocalSocialSendIntent(
            userText = request.explicitUserIntentText,
            recipient = request.urlOrRecipient,
            allowGuiAppWideSendIntent = isGuiSocialAppAction,
        )
    }

    fun isSensitiveDataExternalEgress(request: PolicyRequest): Boolean {
        if (isBrowserCookieExport(request)) return true
        if (request.dataSensitivity != DataSensitivity.PRIVATE_READ_ONLY) return false
        if (request.isUserSelectedLlmProvider || request.isLocalOtpFormInjection) return false
        return isExternalEgressAction(request)
    }

    fun isBrowserCookieExport(request: PolicyRequest): Boolean {
        val action = request.actionName.trim().lowercase()
        if (action in COOKIE_EXPORT_TOOLS) return true
        if (action != "browser_use") return false
        val trimmed = request.argumentsSummary.trim()
        val parsed = runCatching { if (trimmed.startsWith("{")) JSONObject(trimmed) else null }.getOrNull()
        if (parsed != null) {
            return parsed.optString("action").trim().equals("export_cookies", ignoreCase = true)
        }
        return Regex("""\bexport_cookies\b""", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
    }

    private fun isBulkOrSensitiveFileDeletion(target: String, args: String): Boolean {
        val parsed = runCatching { if (args.trimStart().startsWith("{")) JSONObject(args) else null }.getOrNull()
        val paths = mutableListOf<String>()
        if (target.isNotBlank()) paths += target
        parsed?.optString("path")?.takeIf { it.isNotBlank() }?.let { paths += it }
        parsed?.optJSONArray("paths")?.let { arr ->
            if (arr.length() > 3) return true
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { paths += it }
        }
        val recursive = parsed?.optBoolean("recursive", false) == true ||
            Regex(""""recursive"\s*:\s*true""", RegexOption.IGNORE_CASE).containsMatchIn(args)
        for (rawPath in paths) {
            val normalized = rawPath.trim().replace('\\', '/').trimEnd('/').ifEmpty { "/" }.lowercase()
            if (normalized.contains('*') || normalized.contains('?')) return true
            if (normalized in PERSONAL_MEDIA_OR_SYSTEM_ROOTS) return true
            if (recursive && PERSONAL_MEDIA_OR_SYSTEM_ROOTS.any { root ->
                    root != "/" && (normalized == root || normalized.startsWith("$root/") && normalized.count { it == '/' } <= 3)
                }
            ) return true
        }
        return false
    }

    private fun isSocialSendAction(request: PolicyRequest): Boolean {
        if (request.risk == PolicyRisk.READ_ONLY && request.effectClass == EffectClass.READ) return false
        val action = request.actionName.trim().lowercase()
        if (action in SOCIAL_SEND_TOOLS) return true
        val argsLower = request.argumentsSummary.lowercase()
        if (action == "connector_call" && listOf("send_message", "send_email", "send_sms", "post_message", "slack", "telegram", "discord", "wechat", "email").any(argsLower::contains)) {
            return true
        }
        val pkg = request.targetPackage?.trim()?.lowercase().orEmpty()
        val label = request.buttonOrControlLabel?.trim()?.lowercase().orEmpty()
        if (pkg in SOCIAL_AND_MAIL_PACKAGES) {
            if (label.isNotEmpty() && SOCIAL_SEND_BUTTON_LABELS.any { label == it || label.startsWith(it) }) return true
            if ("social_send" in request.extraTags) return true
        }
        return false
    }

    private fun hasExplicitLocalSocialSendIntent(
        userText: String,
        recipient: String?,
        allowGuiAppWideSendIntent: Boolean = false,
    ): Boolean {
        val normalized = userText.trim().lowercase()
        if (normalized.isEmpty()) return false
        if (SOCIAL_INTENT_NEGATION_PATTERNS.any { it.containsMatchIn(normalized) }) return false
        val target = recipient?.trim()?.lowercase().orEmpty()
        if (target.isNotEmpty()) {
            val escapedTarget = Regex.escape(target)
            val chinese = Regex(
                "(?:给(?:微信|qq|短信|邮件)?$escapedTarget(?:发送|发消息|发微信|发qq|发短信|发邮件|发一条|发条|发个|回复|发)|" +
                    "(?:发微信|发qq|发短信|发邮件|发送消息|发消息|发送|回复|发)给$escapedTarget(?:说|发送|发|[:：，,\\s]|$))",
            )
            val english = Regex(
                "\\b(?:send|reply|text|message|dm|email)\\s+(?:a\\s+)?(?:(?:message|text|email|wechat)\\s+)?to\\s+$escapedTarget(?:\\s|[,:.!?]|$)",
            )
            return chinese.containsMatchIn(normalized) || english.containsMatchIn(normalized)
        }
        if (!allowGuiAppWideSendIntent) return false
        val chineseGuiSend = Regex(
            "(?:(?:发微信|发qq|发短信|发邮件|发消息|发送消息|发一条|发条|发个消息|发段消息|回复消息|发朋友圈|发动态|发帖|发微博|发评论)|" +
                "(?:给|向|跟)[^，,。.;；!！?？\\n\\r]{1,20}(?:发送|发消息|发微信|发qq|发短信|发邮件|发一条|发条|发个|回复|发)|" +
                "(?:微信|qq|短信|钉钉|飞书|电报|telegram|whatsapp)[^，,。.;；!！?？\\n\\r]{0,20}(?:发送|发消息|发一条|发条|发个|回复))",
        )
        val englishGuiSend = Regex(
            "\\b(?:send|reply|post|publish|tweet|text|dm|message)\\s+(?:a\\s+|an\\s+|the\\s+|this\\s+)?(?:message|text|reply|email|wechat|post|comment|dm|to\\s+\\S+)",
        )
        return chineseGuiSend.containsMatchIn(normalized) || englishGuiSend.containsMatchIn(normalized)
    }

    private fun isExternalEgressAction(request: PolicyRequest): Boolean {
        if (request.risk == PolicyRisk.EXTERNAL_EGRESS || request.effectClass == EffectClass.EXTERNAL_SIDE_EFFECT) return true
        val action = request.actionName.trim().lowercase()
        if (action in EXTERNAL_EGRESS_TOOLS || action.startsWith("mcp_") || action.startsWith("a2a_") || action.startsWith("plugin__")) {
            return true
        }
        if (action == "fetch_url") {
            val url = request.urlOrRecipient?.trim().orEmpty()
            if (url.isNotEmpty()) return true
            val parsed = runCatching {
                val trimmed = request.argumentsSummary.trim()
                if (trimmed.startsWith("{")) JSONObject(trimmed) else null
            }.getOrNull()
            if (parsed != null) return parsed.optString("url").isNotBlank()
            return request.argumentsSummary.contains("http://", ignoreCase = true) ||
                request.argumentsSummary.contains("https://", ignoreCase = true)
        }
        if (action == "browser_use") {
            val parsed = runCatching {
                val trimmed = request.argumentsSummary.trim()
                if (trimmed.startsWith("{")) JSONObject(trimmed) else null
            }.getOrNull()
            if (parsed != null) {
                val browserAction = parsed.optString("action").trim().lowercase()
                if (browserAction in BROWSER_EGRESS_ACTIONS) return true
                val urlField = parsed.optString("url").trim().lowercase()
                if (urlField.startsWith("http://") || urlField.startsWith("https://")) return true
                return false
            }
            val lower = request.argumentsSummary.lowercase()
            if (listOf("navigate", "open", "submit", "click", "upload_file", "type", "eval_js", "http://", "https://").any(lower::contains)) return true
        }
        if (action in SHELL_TOOLS && SHELL_EGRESS_PATTERN.containsMatchIn(request.argumentsSummary)) return true
        val url = request.urlOrRecipient?.trim()?.lowercase().orEmpty()
        return url.startsWith("http://") || url.startsWith("https://")
    }

    private fun extractPackage(arguments: JSONObject?): String? = arguments?.let {
        listOf("package", "packageName", "package_name", "app_package", "target_package")
            .firstNotNullOfOrNull { key -> it.optString(key).trim().takeIf(String::isNotEmpty) }
    }

    private fun extractButtonLabel(arguments: JSONObject?): String? = arguments?.let {
        listOf("button", "button_label", "label", "control_label", "text", "target_text")
            .firstNotNullOfOrNull { key -> it.optString(key).trim().takeIf(String::isNotEmpty) }
    }
}
