package io.github.mangi.nexo.fork.tasks

import java.text.Normalizer
import org.json.JSONObject

/**
 * Fast, deterministic, zero-LLM semantic notification classifier for proactive proposals.
 * Runs non-blocking from the host notification listener and enforces:
 * - RL4 safety guard: OTP / verification code notifications are strictly excluded from proposals & egress.
 * - Noise/promo filtering so low-signal notifications produce zero DB writes.
 */
object ProactiveNotificationClassifier {
    private val ownPackages = setOf(
        "io.github.zhh_lgtm.nexo",
        "io.github.mangi.nexo",
    )

    private val ignoredPackages = setOf(
        "android",
        "com.android.systemui",
        "com.android.providers.downloads",
        "com.google.android.music",
        "com.netease.cloudmusic",
        "com.tencent.qqmusic",
    )

    private val promoNoiseRegex = Regex(
        "领券|优惠券|限时特惠|满\\d+减\\d+|立减|抽奖|免费领|大促|秒杀|热销|广告|推荐办理|借款额度|贷款额度|猜你喜欢|签到领",
    )

    // RL4 Guard: strictly exclude OTP / SMS verification codes from proactive capture & egress.
    private val otpRegex = Regex(
        "(?i)(?:验证码|动态码|校验码|动态密码|一次性密码|安全码|登录码|确认码|(?<![a-z])otp(?![a-z])|verification\\s*code|security\\s*code|passcode|one[-\\s]?time\\s*(?:code|password))",
    )

    // 1. Express Pickup Codes
    private val expressPackages = setOf(
        "com.cainiao.wireless",
        "com.sf.activity",
        "com.jingdong.app.mall",
        "com.fcbox.hivebox",
        "com.zto.express",
        "com.yto.express",
        "com.yunda.app",
    )
    private val expressKeywordRegex = Regex(
        "菜鸟|丰巢|顺丰|京东快递|中通|圆通|申通|韵达|极兔|邮政|驿站|快递柜|速递易|兔喜|妈妈驿站|取件码|提货码|取货码|凭码取件|已到达.*柜|包裹已到",
    )
    private val expressCodeRegex = Regex(
        "(?i)(?:取件码|提货码|取货码|取件号|凭码|凭|开箱码)[：:\\s为是]*([A-Za-z0-9]{1,3}[-－][A-Za-z0-9]{1,4}(?:[-－][A-Za-z0-9]{1,4})?|[A-Za-z]?\\d{4,8})",
    )
    private val expressStations = listOf(
        "菜鸟驿站", "丰巢快递柜", "丰巢", "顺丰", "京东快递", "中通", "圆通", "申通", "韵达", "极兔", "速递易", "兔喜", "妈妈驿站", "驿站", "快递柜",
    )

    // 2. Flight / High-Speed Train Updates
    private val travelPackages = setOf(
        "com.MobileTicket",
        "com.umetrip.android.msky.app",
        "com.feeyo.vz.pro.cdm",
        "ctrip.android.view",
        "com.Qunar",
        "com.taobao.trip",
    )
    private val travelKeywordRegex = Regex(
        "航班|登机口|值机|起飞|降落|延误|晚点|备降|高铁|动车|车次|检票口|候车室|发车|12306|航旅纵横|飞常准",
    )
    private val flightNumberRegex = Regex(
        "\\b((?:CA|MU|CZ|HU|MF|ZH|3U|SC|9C|HO|FM|KN|EU|GS|JD|PN|TV|GJ|OQ|BK|DZ|QW|Y8|AQ|8L|G5|KY|NS|DR|RY|UQ|LT|A6)\\d{3,4})\\b",
    )
    private val trainNumberRegex = Regex(
        "\\b([GDCZTK]\\d{1,4})\\b",
    )
    private val gateOrCheckRegex = Regex(
        "(?:登机口|检票口)(?:变更|调整|改)?[：:\\s为是至到]*([A-Za-z0-9]{1,6})",
    )
    private val urgentTravelStatusRegex = Regex(
        "晚点|延误|取消|变更|调整|开始登机|开始检票|催促登机|登机口|检票口",
    )

    // 3. Bank / Alipay / WeChat / Subscription Charges & Renewals
    private val billPackages = setOf(
        "com.eg.android.AlipayGphone",
        "com.tencent.mm",
        "com.unionpay",
        "com.icbc",
        "com.chinamworld.main",
        "cmb.pb",
        "com.android.bankabc",
    )
    private val billKeywordRegex = Regex(
        "扣款|已扣费|扣费通知|自动续费|续费提醒|即将续费|会员续费|账单已出|账单提醒|还款提醒|到期还款|信用卡账单|代扣|花呗账单|白条账单|支出\\s*[¥￥]?\\d|消费\\s*[¥￥]?\\d",
    )
    private val billRenewalRegex = Regex("自动续费|续费|订阅|扣费")
    private val amountRegex = Regex("(?:[¥￥]|RMB|人民币)\\s*(\\d+(?:\\.\\d{1,2})?)|(\\d+(?:\\.\\d{1,2})?)\\s*元")

    // 4. Urgent Meeting / Deadline Notices
    private val meetingKeywordRegex = Regex(
        "(?i)会议即将开始|日程提醒|邀请你加入会议|腾讯会议|飞书会议|钉钉会议|zoom\\s*meeting|teams\\s*meeting|入会|截止提醒|即将截止|(?<![a-z])deadline(?![a-z])|即将超时|待审批提醒",
    )
    private val urgentMeetingRegex = Regex("即将开始|立即入会|紧急|即将超时|即将截止|还有\\s*(?:5|10|15|30)\\s*分钟")

    fun isOtpNotification(title: String?, text: String?, subText: String? = null): Boolean {
        val combined = listOfNotNull(title, text, subText).joinToString(" ")
        if (combined.isBlank()) return false
        return otpRegex.containsMatchIn(Normalizer.normalize(combined, Normalizer.Form.NFKC))
    }

    fun classify(
        packageName: String,
        title: String?,
        text: String?,
        subText: String? = null,
        postedAt: Long = System.currentTimeMillis(),
    ): ProactiveProposalDraft? {
        val pkg = packageName.trim()
        if (pkg.isEmpty() || pkg in ownPackages || pkg in ignoredPackages) return null

        val safeTitle = title.orEmpty().trim().take(240)
        val safeText = text.orEmpty().trim().take(800)
        val safeSub = subText.orEmpty().trim().take(200)
        val combined = listOf(safeTitle, safeText, safeSub).filter(String::isNotBlank).joinToString(" ")
        if (combined.length < 4) return null

        // RL4 Hard Red Line: never extract or propagate OTP / verification codes.
        if (isOtpNotification(title, text, subText)) return null

        classifyExpress(pkg, combined)?.let { return it }
        classifyTravel(pkg, safeTitle, combined, postedAt)?.let { return it }

        if (promoNoiseRegex.containsMatchIn(combined)) return null

        classifyBill(pkg, safeTitle, combined, postedAt)?.let { return it }
        classifyMeeting(pkg, safeTitle, combined, postedAt)?.let { return it }
        return null
    }

    private fun classifyExpress(pkg: String, combined: String): ProactiveProposalDraft? {
        if (pkg !in expressPackages && !expressKeywordRegex.containsMatchIn(combined)) return null
        val codeMatch = expressCodeRegex.find(combined) ?: return null
        val code = codeMatch.groupValues[1].replace('－', '-').trim()
        if (code.length < 4) return null
        val station = expressStations.firstOrNull { combined.contains(it) } ?: "快递驿站"
        val payload = JSONObject()
            .put("code", code)
            .put("station", station)
            .put("sourcePackage", pkg)
            .toString()
        return ProactiveProposalDraft(
            dedupKey = "express:${code.uppercase()}",
            category = ProactiveProposalCategory.EXPRESS,
            urgency = ProactiveProposalUrgency.HIGH,
            title = "取件码 $code",
            shortSummary = station.take(12),
            sourcePackage = pkg,
            actionType = ProactiveActions.ACTION_COPY_CODE,
            actionPayloadJson = payload,
            ttlMs = 48L * 60L * 60L * 1_000L,
            cooldownMs = 12L * 60L * 60L * 1_000L,
        )
    }

    private fun classifyTravel(
        pkg: String,
        title: String,
        combined: String,
        postedAt: Long,
    ): ProactiveProposalDraft? {
        if (pkg !in travelPackages && !travelKeywordRegex.containsMatchIn(combined)) return null
        val flight = flightNumberRegex.find(combined)?.groupValues?.get(1)
        val train = if (flight == null) trainNumberRegex.find(combined)?.groupValues?.get(1) else null
        val number = flight ?: train.orEmpty()
        val hasStatus = urgentTravelStatusRegex.containsMatchIn(combined)
        if (number.isEmpty() && !hasStatus) return null

        val statusLabel = when {
            combined.contains("取消") -> "已取消"
            combined.contains("晚点") || combined.contains("延误") -> "延误提醒"
            combined.contains("开始登机") -> "开始登机"
            combined.contains("开始检票") -> "开始检票"
            combined.contains("登机口") -> "登机口更新"
            combined.contains("检票口") -> "检票口更新"
            else -> "行程更新"
        }
        val gateInfo = gateOrCheckRegex.find(combined)?.let { match ->
            val label = if (combined.contains("检票口")) "检票口" else "登机口"
            "$label ${match.groupValues[1]}"
        }
        val proposalTitle = if (number.isNotEmpty()) "$number $statusLabel" else statusLabel
        val shortSummary = (gateInfo ?: "核对行程变动").take(12)
        val hourBucket = postedAt / (30L * 60L * 1_000L)
        val dedupSeed = number.ifBlank { title.hashCode().toString() }
        val payload = JSONObject()
            .put("number", number)
            .put("status", statusLabel)
            .put("gate", gateInfo.orEmpty())
            .put("snippet", combined.take(200))
            .toString()
        return ProactiveProposalDraft(
            dedupKey = "travel:$dedupSeed:$statusLabel:$hourBucket",
            category = ProactiveProposalCategory.TRAVEL,
            urgency = if (hasStatus) ProactiveProposalUrgency.HIGH else ProactiveProposalUrgency.NORMAL,
            title = proposalTitle.take(22),
            shortSummary = shortSummary,
            sourcePackage = pkg,
            actionType = ProactiveActions.ACTION_OPEN_TRAVEL_BRIEF,
            actionPayloadJson = payload,
            ttlMs = 24L * 60L * 60L * 1_000L,
            cooldownMs = 30L * 60L * 1_000L,
        )
    }

    private fun classifyBill(
        pkg: String,
        title: String,
        combined: String,
        postedAt: Long,
    ): ProactiveProposalDraft? {
        if (!billKeywordRegex.containsMatchIn(combined) &&
            !(pkg in billPackages && (combined.contains("扣款") || combined.contains("账单") || combined.contains("续费")))
        ) {
            return null
        }
        val amountMatch = amountRegex.find(combined)
        val amountStr = amountMatch?.let { m ->
            m.groupValues[1].ifBlank { m.groupValues[2] }
        }.orEmpty()
        val amountVal = amountStr.toDoubleOrNull()
        val isRenewal = billRenewalRegex.containsMatchIn(combined)
        val proposalTitle = when {
            isRenewal && amountStr.isNotEmpty() -> "续费扣款 ¥$amountStr"
            isRenewal -> "自动续费提醒"
            amountStr.isNotEmpty() -> "账单扣款 ¥$amountStr"
            else -> "账单提醒"
        }
        val shortSummary = when {
            isRenewal -> "核对自动续费"
            combined.contains("还款") -> "核对还款日期"
            else -> "核对消费账单"
        }
        val dayBucket = postedAt / (6L * 60L * 60L * 1_000L)
        val payload = JSONObject()
            .put("amount", amountStr)
            .put("isRenewal", isRenewal)
            .put("title", title.take(80))
            .put("snippet", combined.take(180))
            .toString()
        val urgency = if (isRenewal || (amountVal != null && amountVal >= 100.0)) {
            ProactiveProposalUrgency.NORMAL
        } else {
            ProactiveProposalUrgency.LOW
        }
        return ProactiveProposalDraft(
            dedupKey = "bill:$pkg:${amountStr.ifBlank { title.hashCode().toString() }}:$dayBucket",
            category = ProactiveProposalCategory.BILL,
            urgency = urgency,
            title = proposalTitle.take(22),
            shortSummary = shortSummary.take(12),
            sourcePackage = pkg,
            actionType = ProactiveActions.ACTION_REVIEW_BILL,
            actionPayloadJson = payload,
            ttlMs = 72L * 60L * 60L * 1_000L,
            cooldownMs = 6L * 60L * 60L * 1_000L,
        )
    }

    private fun classifyMeeting(
        pkg: String,
        title: String,
        combined: String,
        postedAt: Long,
    ): ProactiveProposalDraft? {
        if (!meetingKeywordRegex.containsMatchIn(combined)) return null
        val isUrgent = urgentMeetingRegex.containsMatchIn(combined)
        val proposalTitle = when {
            title.length in 2..16 -> title
            combined.contains("截止") || combined.contains("deadline", ignoreCase = true) -> "截止时间提醒"
            else -> "即将开始的会议"
        }
        val shortSummary = if (combined.contains("截止") || combined.contains("deadline", ignoreCase = true)) {
            "检查待办截止"
        } else {
            "查看会前要点"
        }
        val bucket = postedAt / (30L * 60L * 1_000L)
        val payload = JSONObject()
            .put("title", title.take(100))
            .put("snippet", combined.take(200))
            .toString()
        return ProactiveProposalDraft(
            dedupKey = "meeting:$pkg:${title.lowercase().hashCode()}:$bucket",
            category = ProactiveProposalCategory.MEETING,
            urgency = if (isUrgent) ProactiveProposalUrgency.HIGH else ProactiveProposalUrgency.NORMAL,
            title = proposalTitle.take(22),
            shortSummary = shortSummary.take(12),
            sourcePackage = pkg,
            actionType = ProactiveActions.ACTION_PREPARE_MEETING_BRIEF,
            actionPayloadJson = payload,
            ttlMs = 4L * 60L * 60L * 1_000L,
            cooldownMs = 30L * 60L * 1_000L,
        )
    }
}
