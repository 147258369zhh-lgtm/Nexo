package io.github.mangi.nexo.ui.pages.providers

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.model.EmbeddedMagpieDaemon
import io.github.mangi.nexo.agent.model.MagpieAccountEntry
import io.github.mangi.nexo.agent.model.MagpieCheckinRecord
import io.github.mangi.nexo.agent.model.MagpieCheckinSnapshot
import io.github.mangi.nexo.agent.model.MagpieDailyCheckinScheduler
import io.github.mangi.nexo.agent.model.MagpiePresetEntry
import io.github.mangi.nexo.agent.model.MagpiePresetRegion
import io.github.mangi.nexo.agent.model.MagpieProviderEntry
import io.github.mangi.nexo.agent.model.MagpieQuotaCard
import io.github.mangi.nexo.agent.model.MagpieRoutingConfig
import io.github.mangi.nexo.agent.model.MagpieSignInSessionState
import io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.usesEmbeddedMagpie
import io.github.mangi.nexo.data.model.usesMagpieGateway
import io.github.mangi.nexo.data.provider.ProviderConnectionProfile
import io.github.mangi.nexo.data.repository.ModelRepository
import io.github.mangi.nexo.data.repository.ProviderCredentialRepository
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.maskGatewayDisplayUrl
import io.github.mangi.nexo.data.repository.normalizeGatewayDisplayName
import io.github.mangi.nexo.data.repository.sanitizeGatewayLabel
import io.github.mangi.nexo.data.repository.ProviderSettingsService
import io.github.mangi.nexo.data.repository.RemoteModelFetcher
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.data.repository.SoftwareAccountConnection
import io.github.mangi.nexo.ui.ProviderSettingsLoadState
import io.github.mangi.nexo.ui.asProviderSettingsLoadState
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoDialogActionStack
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoInputField
import io.github.mangi.nexo.ui.components.NexoSegmentedTabs
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.components.UnifiedBrandAvatar
import io.github.mangi.nexo.ui.components.magpieBrandLogoRes
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class MagpieOAuthOption(
    val id: String,
    val agent: String,
    val site: String = "",
    val accent: Color,
    val authTag: String,
    val title: String,
    val summary: String,
)

private val MagpieOAuthOptions = listOf(
    MagpieOAuthOption(
        id = "codex-oauth",
        agent = "codex",
        accent = Color(0xFF10A37F),
        authTag = "OAuth",
        title = "Codex · 浏览器授权",
        summary = "浏览器授权回跳，支持粘贴回调",
    ),
    MagpieOAuthOption(
        id = "codex-device",
        agent = "codex",
        site = "device",
        accent = Color(0xFF0E8F6E),
        authTag = "设备码",
        title = "Codex · 设备码",
        summary = "输入 8 位一次性设备码快速接入",
    ),
    MagpieOAuthOption(
        id = "chatgpt-api",
        agent = "chatgpt-api",
        accent = Color(0xFF1A7F64),
        authTag = "OAuth",
        title = "ChatGPT API",
        summary = "接入官方账号至网关路由池",
    ),
    MagpieOAuthOption(
        id = "copilot",
        agent = "copilot",
        accent = Color(0xFF6E56CF),
        authTag = "设备码",
        title = "GitHub Copilot",
        summary = "设备码授权接入 Copilot 模型",
    ),
    MagpieOAuthOption(
        id = "gemini",
        agent = "gemini",
        accent = Color(0xFF3B82F6),
        authTag = "OAuth",
        title = "Google Gemini",
        summary = "Google 账号授权接入 Gemini",
    ),
    MagpieOAuthOption(
        id = "antigravity",
        agent = "antigravity",
        accent = Color(0xFF0284C7),
        authTag = "OAuth",
        title = "Antigravity",
        summary = "接入 Antigravity 账号统一路由",
    ),
    MagpieOAuthOption(
        id = "claude",
        agent = "claude",
        accent = Color(0xFFD97706),
        authTag = "OAuth",
        title = "Claude",
        summary = "接入 Claude Pro / Max 额度",
    ),
)

private val MagpieCNAccountOptions = listOf(
    MagpieOAuthOption(
        id = "workbuddy",
        agent = "workbuddy",
        accent = Color(0xFF006EFF),
        authTag = "WebView",
        title = "WorkBuddy 国内版",
        summary = "微信 / 手机 / 企微快捷登录",
    ),
    MagpieOAuthOption(
        id = "workbuddy-ai",
        agent = "workbuddy-ai",
        accent = Color(0xFF0284C7),
        authTag = "浏览器",
        title = "WorkBuddy 国际版",
        summary = "系统浏览器完成 Google / 国际账号登录",
    ),
    MagpieOAuthOption(
        id = "trae-cn",
        agent = "trae-cn",
        accent = Color(0xFF10B981),
        authTag = "WebView",
        title = "TRAE CN 个人版",
        summary = "自动拦截回调并签发设备凭据",
    ),
    MagpieOAuthOption(
        id = "trae-cn-ent",
        agent = "trae-cn",
        site = "enterprise",
        accent = Color(0xFF059669),
        authTag = "WebView",
        title = "TRAE 企业版",
        summary = "通过企业控制台登录企业席位",
    ),
    MagpieOAuthOption(
        id = "qoder-cn",
        agent = "qoder-cn",
        accent = Color(0xFFFF6A00),
        authTag = "PKCE",
        title = "Qoder 国内版",
        summary = "阿里云账号 / 手机号授权接入",
    ),
    MagpieOAuthOption(
        id = "qoder",
        agent = "qoder",
        accent = Color(0xFFEA580C),
        authTag = "PKCE",
        title = "Qoder 国际版",
        summary = "国际版接入 Ultimate 与多模型",
    ),
    MagpieOAuthOption(
        id = "qwenwork",
        agent = "qwenwork",
        accent = Color(0xFF615CED),
        authTag = "PKCE",
        title = "千问办公",
        summary = "千问办公标准与高级模型接入",
    ),
    MagpieOAuthOption(
        id = "mimo-app",
        agent = "mimo-app",
        accent = Color(0xFFFF6900),
        authTag = "扫码",
        title = "小米 MiMo",
        summary = "小米账号 / 扫码授权接入",
    ),
    MagpieOAuthOption(
        id = "zcode-bigmodel",
        agent = "zcode",
        site = "bigmodel",
        accent = Color(0xFF3366FF),
        authTag = "WebView",
        title = "智谱 ZCode",
        summary = "智谱 Coding Plan 自动签发",
    ),
    MagpieOAuthOption(
        id = "zcode-zai",
        agent = "zcode",
        site = "zai",
        accent = Color(0xFF2563EB),
        authTag = "WebView",
        title = "Z.ai 国际版",
        summary = "Z.ai 账号接入 GLM 编程套餐",
    ),
)

private data class BrandVisualSpec(
    val displayName: String,
    val accent: Color,
    val tagline: String,
)

private fun brandSpecForPreset(preset: MagpiePresetEntry): BrandVisualSpec = when (preset.id) {
    "deepseek" -> BrandVisualSpec("DeepSeek 深度求索", Color(0xFF4D6BFE), "官方按量 · 双协议反代")
    "moonshot-cn" -> BrandVisualSpec("Kimi · 月之暗面", Color(0xFF1F2937), "月之暗面中国站节点")
    "kimi-code-cn" -> BrandVisualSpec("Kimi Code 会员", Color(0xFF111827), "Kimi 会员专属编码端点")
    "zhipu" -> BrandVisualSpec("智谱 GLM", Color(0xFF3366FF), "Coding Plan 与按量 API")
    "minimax-cn" -> BrandVisualSpec("MiniMax 海螺", Color(0xFFE11D48), "中国站文本与编码反代")
    "stepfun-cn" -> BrandVisualSpec("阶跃星辰 StepFun", Color(0xFF0EA5E9), "Step Plan 订阅与按量")
    "xiaomi" -> BrandVisualSpec("小米 MiMo", Color(0xFFFF6900), "Token Plan 与按量节点")
    "longcat" -> BrandVisualSpec("美团 LongCat", Color(0xFFF0B429), "开放平台双协议接入")
    "baidu-qianfan" -> BrandVisualSpec("百度千帆", Color(0xFF2468F2), "Token Plan 与 V2 按量")
    "tencent-cloud" -> BrandVisualSpec("腾讯云 TokenHub", Color(0xFF0052D9), "混元与多模型统一接入")
    "huaweicloud" -> BrandVisualSpec("华为云 MaaS", Color(0xFFC7000B), "Token Plan 与按量节点")
    "volcengine" -> BrandVisualSpec("火山方舟 · 豆包", Color(0xFF165DFF), "Coding Plan 与按量 API")
    "volcengine-decision" -> BrandVisualSpec("火山方舟 · 决策模型", Color(0xFF165DFF), "豆包决策推理专用端点")
    "qwen-cn" -> BrandVisualSpec("通义千问 DashScope", Color(0xFF615CED), "阿里云灵积国内节点")
    "qwen-token-plan" -> BrandVisualSpec("通义 Token Plan", Color(0xFF6D28D9), "Qwen AI 订阅套餐节点")
    "bailian-token-plan" -> BrandVisualSpec("阿里云百炼", Color(0xFFFF6A00), "百炼北京订阅与决策模型")
    "bailian-decision" -> BrandVisualSpec("阿里云百炼决策", Color(0xFFFF6A00), "百炼决策专用推理端点")
    "siliconflow" -> BrandVisualSpec("硅基流动", Color(0xFF7C3AED), "高性价比开源模型聚合")
    "modelscope" -> BrandVisualSpec("魔搭社区 ModelScope", Color(0xFF624AFF), "阿里魔搭模型推理 API")
    "302ai" -> BrandVisualSpec("302.AI", Color(0xFF7C5CFF), "国内直连全模型中转")
    "aihubmix" -> BrandVisualSpec("AiHubMix", Color(0xFF059669), "国内直连多模型中转池")
    "cherryin" -> BrandVisualSpec("CherryIN", Color(0xFFE11D48), "多模型聚合中转平台")
    "yylx" -> BrandVisualSpec("鱼鱼连线", Color(0xFF0284C7), "国内专线与全球加速节点")
    "openai" -> BrandVisualSpec("OpenAI", Color(0xFF10A37F), "官方 Chat / Responses API")
    "anthropic" -> BrandVisualSpec("Anthropic Claude", Color(0xFFD97706), "官方 Claude Messages API")
    "google" -> BrandVisualSpec("Google Gemini", Color(0xFF2563EB), "AI Studio 官方开发者 API")
    "openrouter" -> BrandVisualSpec("OpenRouter", Color(0xFF4F46E5), "全球多模型聚合路由")
    else -> BrandVisualSpec(
        displayName = sanitizeGatewayLabel(preset.name),
        accent = if (preset.regionGroup == "cn") Color(0xFF2E6BFF) else Color(0xFF6366F1),
        tagline = sanitizeGatewayLabel(preset.note).ifBlank { if (preset.regions.isNotEmpty()) "${preset.regions.size} 个区域/套餐可选" else "API Key 多池反代" },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MagpieAccountsScreen(onBack: () -> Unit, onOpenProvider: (String) -> Unit) {
    val context = LocalContext.current
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val accountNameFormat = stringResource(R.string.magpie_account_name)
    val scope = rememberCoroutineScope()
    val catalog by remember { ProviderRepository.settingsCatalog() }.collectAsStateWithLifecycle()
    val loadState = catalog.asProviderSettingsLoadState()
    val providers = (loadState as? ProviderSettingsLoadState.Loaded)?.providers.orEmpty()

    var refreshTrigger by remember { mutableIntStateOf(0) }
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refreshTrigger++ }

    var daemonOnline by remember { mutableStateOf(false) }
    var daemonStatusMessage by remember { mutableStateOf("正在唤醒账号常驻反代网关…") }
    var daemonAccounts by remember { mutableStateOf<List<MagpieAccountEntry>>(emptyList()) }
    var daemonProviders by remember { mutableStateOf<List<MagpieProviderEntry>>(emptyList()) }
    var daemonPresets by remember { mutableStateOf<List<MagpiePresetEntry>>(emptyList()) }
    val quotaCards by UnifiedAccountQuotaRepository.magpieCards.collectAsStateWithLifecycle()
    var routingConfig by remember { mutableStateOf(MagpieRoutingConfig()) }
    var checkinSnapshot by remember { mutableStateOf<MagpieCheckinSnapshot?>(null) }
    var checkingInAll by remember { mutableStateOf(false) }
    var checkingInPin by remember { mutableStateOf<String?>(null) }
    var refreshingQuotas by remember { mutableStateOf(false) }
    var autoCheckinEnabled by remember { mutableStateOf(MagpieDailyCheckinScheduler.isEnabled(context)) }
    var includeGrowthTasks by remember { mutableStateOf(MagpieDailyCheckinScheduler.includeGrowthTasks(context)) }
    var lastCheckinSummary by remember { mutableStateOf(MagpieDailyCheckinScheduler.lastSummary(context)) }
    var editingAliasAccount by remember { mutableStateOf<MagpieAccountEntry?>(null) }
    var aliasDraft by rememberSaveable { mutableStateOf("") }
    var savingAlias by remember { mutableStateOf(false) }
    var activeSignIn by remember { mutableStateOf<MagpieSignInSessionState?>(null) }
    var activeSignInTitle by rememberSaveable { mutableStateOf("") }
    var pastedCallbackUrl by rememberSaveable { mutableStateOf("") }
    var showCallbackInput by rememberSaveable { mutableStateOf(false) }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    var isErrorBanner by remember { mutableStateOf(false) }
    var browserError by remember { mutableStateOf<String?>(null) }
    var syncingModels by remember { mutableStateOf(false) }

    suspend fun syncMagpieGatewayProvider(): String {
        val existingGateway = withContext(Dispatchers.IO) {
            ProviderRepository.providerById(EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID)
        } as? OpenAiCompatibleProviderSetting
        val gatewayProvider = existingGateway?.copy(
            name = normalizeGatewayDisplayName(existingGateway.id, EmbeddedMagpieConnection.GATEWAY_MODE, existingGateway.name),
            isEnabled = true,
            endpointMode = EmbeddedMagpieConnection.GATEWAY_MODE,
        ) ?: OpenAiCompatibleProviderSetting(
            id = EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID,
            name = "账号网关",
            baseUrl = EmbeddedMagpieConnection.GATEWAY_DEFAULT_BASE_URL,
            sourceType = ProviderSourceTypes.CUSTOM,
            apiKey = "",
            isEnabled = true,
            isBuiltIn = false,
            endpointMode = EmbeddedMagpieConnection.GATEWAY_MODE,
            authMode = ProviderAuthModes.API_KEY,
        )
        val saved = withContext(Dispatchers.IO) {
            ProviderSettingsService(context.applicationContext).save(gatewayProvider)
        }
        val catalog = RemoteModelFetcher.fetchCatalog(saved).getOrThrow()
        val result = ModelRepository.syncRemoteCatalog(catalog)
        RuntimeConfigRepository.syncToRemotePreferences(NexoApp.serviceInstance)
        return "已同步 ${result.fetchedCount} 个网关反代模型到模型选择器"
    }

    suspend fun refreshDaemonState() {
        try {
            withContext(Dispatchers.IO) { EmbeddedMagpieDaemon.ensureRunning(context.applicationContext) }
            val accounts = EmbeddedMagpieDaemon.listAccounts()
            val keyProviders = EmbeddedMagpieDaemon.listProviders()
            val presets = EmbeddedMagpieDaemon.listPresets()
            daemonOnline = true
            daemonAccounts = accounts
            daemonProviders = keyProviders
            daemonPresets = presets
            runCatching { EmbeddedMagpieDaemon.getRoutingConfig() }.getOrNull()?.let { routingConfig = it }
            runCatching { EmbeddedMagpieDaemon.getCheckinStatus() }.getOrNull()?.let { checkinSnapshot = it }
            scope.launch { runCatching { UnifiedAccountQuotaRepository.refreshMagpie(force = false) } }
            val total = accounts.size + keyProviders.size
            daemonStatusMessage = if (total == 0) {
                "本地网关已就绪 · 请选择国内或海外平台接入"
            } else {
                "网关运行中 · 已接入 $total 个反代通道"
            }
            // Auto-heal gateway model catalog when upgraded from older schema (missing upstreamProviderName)
            // or when multi-account platforms exist without expanded per-account route entries.
            if (total > 0) {
                scope.launch {
                    runCatching {
                        val gw = withContext(Dispatchers.IO) {
                            ProviderRepository.providerById(EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID)
                        }
                        val hasMultiAccountAgent = accounts
                            .filter { it.enabled }
                            .groupingBy { it.agent.lowercase() }
                            .eachCount()
                            .any { it.value >= 2 }
                        val needsSync = gw == null ||
                            gw.models.isEmpty() ||
                            gw.models.any { it.upstreamProviderName.isNullOrBlank() } ||
                            (hasMultiAccountAgent && gw.models.none { '@' in it.modelId.substringBefore('/') })
                        if (needsSync) {
                            syncMagpieGatewayProvider()
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            daemonOnline = false
            daemonStatusMessage = "网关守护进程暂未就绪：${sanitizeGatewayLabel(error.message ?: error.javaClass.simpleName)}"
        }
    }

    val webLoginLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val resultSessionId = result.data
            ?.getStringExtra(MagpieWebLoginActivity.EXTRA_RESULT_SESSION_ID)
            .orEmpty()
        if (MagpieLoginLifecyclePolicy.matchesWebResult(activeSignIn?.id, resultSessionId)) {
            when (result.resultCode) {
                Activity.RESULT_OK -> {
                    val user = result.data?.getStringExtra(MagpieWebLoginActivity.EXTRA_RESULT_USER).orEmpty()
                    val agent = result.data?.getStringExtra(MagpieWebLoginActivity.EXTRA_RESULT_AGENT).orEmpty()
                    activeSignIn = null
                    pastedCallbackUrl = ""
                    showCallbackInput = false
                    isErrorBanner = false
                    busyMessage = "登录成功：${user.ifBlank { agentDisplayName(agent) }}，正在同步模型…"
                    scope.launch {
                        val syncResult = MagpieLoginLifecyclePolicy.completeLogin(
                            refreshDaemon = ::refreshDaemonState,
                            syncModels = ::syncMagpieGatewayProvider,
                        )
                        when (syncResult) {
                            is MagpieLoginModelSyncResult.Success -> busyMessage = "登录成功 · ${syncResult.message}"
                            is MagpieLoginModelSyncResult.Failure -> {
                                isErrorBanner = true
                                busyMessage = "账号已接入，点击「同步模型」载入列表（${syncResult.error.message}）"
                            }
                        }
                        refreshTrigger++
                    }
                }
                MagpieWebLoginActivity.RESULT_ERROR -> {
                    val err = result.data?.getStringExtra(MagpieWebLoginActivity.EXTRA_RESULT_ERROR).orEmpty()
                    isErrorBanner = true
                    busyMessage = "WebView 登录未完成：${err.ifBlank { "请重试或切换外部浏览器" }}"
                    activeSignIn = null
                }
                Activity.RESULT_CANCELED -> Unit
            }
        }
    }

    fun launchWebViewLogin(session: MagpieSignInSessionState, title: String, clearCookies: Boolean = false) {
        if (session.url.isBlank()) return
        val intent = Intent(context, MagpieWebLoginActivity::class.java).apply {
            putExtra(MagpieWebLoginActivity.EXTRA_SESSION_ID, session.id)
            putExtra(MagpieWebLoginActivity.EXTRA_URL, session.url)
            putExtra(MagpieWebLoginActivity.EXTRA_TITLE, title)
            putExtra(MagpieWebLoginActivity.EXTRA_USE_DESKTOP_UA, true)
            putExtra(MagpieWebLoginActivity.EXTRA_CLEAR_COOKIES, clearCookies)
        }
        webLoginLauncher.launch(intent)
    }

    fun formatCheckinSummary(snap: MagpieCheckinSnapshot): String {
        val claimed = snap.records.count { it.outcome == "claimed" }
        val done = snap.records.count { it.outcome == "done" }
        val ownApp = snap.records.count { it.outcome == "own-app" }
        val failed = snap.records.count { it.outcome == "failed" }
        val parts = buildList {
            if (claimed > 0) add("成功 $claimed")
            if (done > 0) add("今日已签 $done")
            if (ownApp > 0) add("需官方端 $ownApp")
            if (failed > 0) add("失败 $failed")
        }
        return if (parts.isEmpty()) "${snap.day} · 暂无可签到账号" else "${snap.day} · ${parts.joinToString(" · ")}"
    }

    fun runAllCheckins() {
        if (checkingInAll) return
        checkingInAll = true
        isErrorBanner = false
        busyMessage = "正在为所有支持账号执行今日签到…"
        scope.launch {
            try {
                val snap = EmbeddedMagpieDaemon.runCheckins(
                    force = false,
                    includeGrowthTasks = includeGrowthTasks,
                )
                checkinSnapshot = snap
                val summary = formatCheckinSummary(snap)
                MagpieDailyCheckinScheduler.recordSummary(context, summary)
                lastCheckinSummary = summary
                busyMessage = "签到完成：$summary"
                runCatching { UnifiedAccountQuotaRepository.refreshMagpie(force = true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                isErrorBanner = true
                busyMessage = "签到失败：${err.message ?: err.javaClass.simpleName}"
            } finally {
                checkingInAll = false
            }
        }
    }

    fun runSingleCheckin(account: MagpieAccountEntry) {
        val key = account.pin.ifBlank { "${account.agent}:${account.user}" }
        if (checkingInPin != null || checkingInAll) return
        checkingInPin = key
        isErrorBanner = false
        scope.launch {
            try {
                val snap = EmbeddedMagpieDaemon.runCheckins(
                    agent = account.agent,
                    user = account.user,
                    force = true,
                    includeGrowthTasks = includeGrowthTasks,
                )
                runCatching { EmbeddedMagpieDaemon.getCheckinStatus() }.getOrNull()?.let { checkinSnapshot = it }
                val rec = snap.records.firstOrNull()
                busyMessage = when (rec?.outcome) {
                    "claimed" -> "${account.displayLabel} 签到成功${if (rec.credit > 0) " +${rec.credit.toInt()} 积分" else ""}"
                    "done" -> "${account.displayLabel} 今日已签到"
                    "own-app" -> rec.message.ifBlank { "${account.displayLabel} 需在官方客户端内手动签到" }
                    "failed" -> {
                        isErrorBanner = true
                        "${account.displayLabel} 签到失败：${rec.message.ifBlank { "请稍后重试" }}"
                    }
                    else -> rec?.message?.ifBlank { "已完成签到检查" } ?: "已完成签到检查"
                }
                runCatching { UnifiedAccountQuotaRepository.refreshMagpie(force = true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                isErrorBanner = true
                busyMessage = "签到失败：${err.message ?: err.javaClass.simpleName}"
            } finally {
                checkingInPin = null
            }
        }
    }

    LaunchedEffect(refreshTrigger) { refreshDaemonState() }

    LaunchedEffect(activeSignIn?.id) {
        val sessionId = activeSignIn?.id?.takeIf(String::isNotBlank) ?: return@LaunchedEffect
        while (true) {
            delay(1_400)
            val updated = try {
                EmbeddedMagpieDaemon.pollSignIn(sessionId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                continue
            }
            if (!MagpieLoginLifecyclePolicy.matchesPollResult(activeSignIn?.id, sessionId, updated.id)) {
                return@LaunchedEffect
            }
            activeSignIn = updated
            when (updated.state) {
                "done" -> {
                    isErrorBanner = false
                    busyMessage = "登录成功：${updated.user.ifBlank { agentDisplayName(updated.agent) }}，正在同步模型…"
                    activeSignIn = null
                    pastedCallbackUrl = ""
                    showCallbackInput = false
                    val syncResult = MagpieLoginLifecyclePolicy.completeLogin(
                        refreshDaemon = ::refreshDaemonState,
                        syncModels = ::syncMagpieGatewayProvider,
                    )
                    when (syncResult) {
                        is MagpieLoginModelSyncResult.Success -> busyMessage = syncResult.message
                        is MagpieLoginModelSyncResult.Failure -> {
                            isErrorBanner = true
                            busyMessage = "账号已接入，点击「同步模型」载入列表（${syncResult.error.message}）"
                        }
                    }
                    refreshTrigger++
                    break
                }
                "failed" -> {
                    isErrorBanner = true
                    busyMessage = "登录未完成：${updated.error.ifBlank { "请重试或粘贴回调链接" }}"
                    activeSignIn = null
                    break
                }
                "canceled" -> {
                    isErrorBanner = false
                    busyMessage = "已取消本次登录"
                    activeSignIn = null
                    break
                }
            }
        }
    }

    val gatewayProvider = providers.firstOrNull { it.usesMagpieGateway }
    val softwareAccounts = providers.filter { ProviderAuthModes.isOAuth(it.authMode) }
    val relayAccounts = providers.filter { it.usesEmbeddedMagpie }
    val totalPoolCount = daemonAccounts.size + daemonProviders.size + softwareAccounts.size
    val syncedModelCount = gatewayProvider?.models?.count { it.isEnabled } ?: 0

    val cnPresets = remember(daemonPresets, searchQuery) {
        val q = searchQuery.trim().lowercase()
        daemonPresets.filter { it.regionGroup == "cn" }.filter { preset ->
            if (q.isEmpty()) true
            else {
                val spec = brandSpecForPreset(preset)
                preset.name.lowercase().contains(q) || preset.id.lowercase().contains(q) ||
                    spec.displayName.lowercase().contains(q) || spec.tagline.lowercase().contains(q)
            }
        }
    }
    val globalPresets = remember(daemonPresets, searchQuery) {
        val q = searchQuery.trim().lowercase()
        daemonPresets.filter { it.regionGroup != "cn" }.filter { preset ->
            if (q.isEmpty()) true
            else {
                val spec = brandSpecForPreset(preset)
                preset.name.lowercase().contains(q) || preset.id.lowercase().contains(q) ||
                    spec.displayName.lowercase().contains(q)
            }
        }
    }
    val filteredCNAccounts = remember(searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) MagpieCNAccountOptions
        else MagpieCNAccountOptions.filter {
            it.id.lowercase().contains(q) || it.title.lowercase().contains(q) ||
                it.agent.lowercase().contains(q) || it.summary.lowercase().contains(q)
        }
    }

    // 国内 / 国际 Preset 接入弹窗状态
    var selectedPresetForAdd by remember { mutableStateOf<MagpiePresetEntry?>(null) }
    var customDialogOpen by remember { mutableStateOf(false) }
    var addRegionId by rememberSaveable { mutableStateOf("") }
    var addDisplayName by rememberSaveable { mutableStateOf("") }
    var addApiKeys by rememberSaveable { mutableStateOf("") }
    var addBaseUrl by rememberSaveable { mutableStateOf("") }
    var addBaseApi by rememberSaveable { mutableStateOf("chat") }
    var addingProvider by remember { mutableStateOf(false) }

    // Grok Nexo 原生直连设备码通道
    var pendingDirect by remember { mutableStateOf<OpenAiCompatibleProviderSetting?>(null) }
    val activeDirect = pendingDirect
    val directStore = remember(activeDirect?.id) { activeDirect?.let { ProviderLoginStore(it.id, scope) } }
    val directState = directStore?.state?.collectAsStateWithLifecycle()?.value
    var directBrowserError by remember(activeDirect?.id) { mutableStateOf<String?>(null) }
    DisposableEffect(directStore) { onDispose { directStore?.close() } }
    LaunchedEffect(directStore) {
        if (directStore != null && activeDirect != null) directStore.connectNew(activeDirect)
    }
    LaunchedEffect(directStore, directState?.prompt) {
        directState?.prompt?.let { directBrowserError = openProviderAccountLink(context, it.authorizationUrl) }
    }
    LaunchedEffect(activeDirect?.id, directState?.account, directState?.phase) {
        if (activeDirect != null && directState?.account != null && !directState.isBusy) {
            pendingDirect = null
            refreshTrigger++
        }
    }

    val filteredOAuth = remember(searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) MagpieOAuthOptions
        else MagpieOAuthOptions.filter {
            it.id.lowercase().contains(q) || it.title.lowercase().contains(q) ||
                it.agent.lowercase().contains(q) || it.summary.lowercase().contains(q)
        }
    }
    val showGrokOption = remember(searchQuery) {
        val q = searchQuery.trim().lowercase()
        q.isEmpty() || "grok".contains(q) || "xai".contains(q) || "设备码".contains(q)
    }

    fun openPresetDialog(preset: MagpiePresetEntry) {
        selectedPresetForAdd = preset
        customDialogOpen = false
        addRegionId = preset.regions.firstOrNull()?.id.orEmpty()
        addDisplayName = brandSpecForPreset(preset).displayName
        addApiKeys = ""
        addBaseUrl = ""
        addBaseApi = "chat"
    }

    fun openCustomDialog() {
        selectedPresetForAdd = null
        customDialogOpen = true
        addRegionId = ""
        addDisplayName = ""
        addApiKeys = ""
        addBaseUrl = ""
        addBaseApi = "chat"
    }

    MiuixScaffoldPage(
        title = stringResource(R.string.magpie_accounts_title),
        onBack = onBack,
        aboveContent = {
            NexoSegmentedTabs(
                tabs = listOf("国内平台", "海外账号", "已接池 ($totalPoolCount)"),
                selectedTabIndex = selectedTab.coerceIn(0, 2),
                onTabSelected = { selectedTab = it },
                modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 6.dp),
            )
        },
        overlay = {
            // 1. 国内 / 海外 Preset 或自定义 Key 接入弹窗
            val editingPreset = selectedPresetForAdd
            NexoWindowDialog(
                show = editingPreset != null || customDialogOpen,
                title = editingPreset?.let { brandSpecForPreset(it).displayName } ?: "接入自定义中转站",
                summary = editingPreset?.let { brandSpecForPreset(it).tagline } ?: "填写兼容 OpenAI / Anthropic 协议的服务地址与 Key",
                onDismissRequest = {
                    if (!addingProvider) {
                        selectedPresetForAdd = null
                        customDialogOpen = false
                    }
                },
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 430.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (editingPreset != null && editingPreset.regions.isNotEmpty()) {
                        val selectedRegion: MagpiePresetRegion? =
                            editingPreset.regions.firstOrNull { it.id == addRegionId } ?: editingPreset.regions.firstOrNull()
                        Text(
                            text = editingPreset.regionLabel.ifBlank { "套餐 / 区域" },
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = FontWeight.SemiBold,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            editingPreset.regions.forEach { reg ->
                                val active = reg.id == selectedRegion?.id
                                SelectablePillChip(
                                    label = reg.name,
                                    selected = active,
                                    onClick = { addRegionId = reg.id },
                                )
                            }
                        }
                        selectedRegion?.let { reg ->
                            val endpoint = reg.chatUrl.ifBlank { reg.responsesUrl.ifBlank { reg.anthropicUrl } }
                            if (endpoint.isNotBlank()) {
                                Text(
                                    text = "接入端点：$endpoint",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.primary,
                                )
                            }
                        }
                    } else if (editingPreset != null) {
                        val endpoint = editingPreset.regions.firstOrNull()?.chatUrl.orEmpty()
                        if (endpoint.isNotBlank()) {
                            Text(
                                text = "接入端点：$endpoint",
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.primary,
                            )
                        }
                    }

                    if (customDialogOpen) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("chat" to "OpenAI Chat", "anthropic" to "Anthropic", "responses" to "Responses").forEach { (id, label) ->
                                SelectablePillChip(
                                    label = label,
                                    selected = addBaseApi == id,
                                    onClick = { addBaseApi = id },
                                )
                            }
                        }
                        NexoTextField(
                            value = addBaseUrl,
                            onValueChange = { addBaseUrl = it.trim() },
                            label = "服务地址",
                            supportingText = "例如 https://api.example.com/v1",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    NexoTextField(
                        value = addDisplayName,
                        onValueChange = { addDisplayName = it.take(48) },
                        label = "通道显示名称",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    NexoTextField(
                        value = addApiKeys,
                        onValueChange = { addApiKeys = it },
                        label = "API Key",
                        supportingText = if (editingPreset?.noKey == true) {
                            "可选，留空使用免费凭证"
                        } else {
                            "支持每行一个，多 Key 自动池化轮询"
                        },
                        singleLine = false,
                        minLines = 2,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    editingPreset?.keysUrl?.takeIf(String::isNotBlank)?.let { keysUrl ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { openProviderAccountLink(context, keysUrl) }
                                .padding(horizontal = 4.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(Icons.Rounded.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp), tint = MiuixTheme.colorScheme.primary)
                            Text("前往官方控制台获取 API Key", style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.primary)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                val canSubmit = !addingProvider && (
                    editingPreset?.noKey == true || addApiKeys.isNotBlank()
                ) && (!customDialogOpen || addBaseUrl.isNotBlank())
                MiuixDialogActions(
                    confirmText = if (addingProvider) "接入中…" else "接入并同步",
                    confirmEnabled = canSubmit,
                    cancelEnabled = !addingProvider,
                    onCancel = {
                        selectedPresetForAdd = null
                        customDialogOpen = false
                    },
                    onConfirm = {
                        val preset = editingPreset
                        scope.launch {
                            addingProvider = true
                            try {
                                val id = EmbeddedMagpieDaemon.addPresetProvider(
                                    preset = preset?.id ?: "custom",
                                    region = addRegionId,
                                    name = addDisplayName.ifBlank { preset?.name ?: "自定义中转" },
                                    apiKey = addApiKeys,
                                    baseUrl = addBaseUrl,
                                    baseApi = addBaseApi,
                                )
                                selectedPresetForAdd = null
                                customDialogOpen = false
                                isErrorBanner = false
                                busyMessage = "已接入 $id，正在同步模型列表…"
                                refreshDaemonState()
                                when (val syncResult = MagpieLoginLifecyclePolicy.syncModelsSafely(::syncMagpieGatewayProvider)) {
                                    is MagpieLoginModelSyncResult.Success -> busyMessage = "已接入 $id · ${syncResult.message}"
                                    is MagpieLoginModelSyncResult.Failure -> {
                                        busyMessage = "通道 $id 已保存，可稍后点击同步模型（${syncResult.error.message}）"
                                    }
                                }
                                refreshTrigger++
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Throwable) {
                                isErrorBanner = true
                                busyMessage = "接入失败：${err.message ?: err.javaClass.simpleName}"
                            } finally {
                                addingProvider = false
                            }
                        }
                    },
                )
            }

            // 2. OAuth / 设备码授权弹窗
            val signIn = activeSignIn
            NexoWindowDialog(
                show = signIn != null,
                title = signIn?.let { "连接 ${agentDisplayName(it.agent)}" } ?: "账号授权",
                summary = if (signIn?.code?.isNotBlank() == true) "请复制下方设备码并在浏览器中确认授权"
                else "授权后将自动回跳 Nexo 并把可用模型汇入账号网关",
                onDismissRequest = {
                    signIn?.let { s ->
                        scope.launch {
                            EmbeddedMagpieDaemon.cancelSignIn(s.id)
                            activeSignIn = null
                            pastedCallbackUrl = ""
                        }
                    }
                },
            ) {
                if (signIn != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 400.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (signIn.code.isNotBlank()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.08f))
                                    .border(1.dp, MiuixTheme.colorScheme.primary.copy(alpha = 0.25f), RoundedCornerShape(16.dp))
                                    .padding(vertical = 14.dp, horizontal = 16.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                SelectionContainer {
                                    Text(
                                        text = signIn.code,
                                        fontSize = 26.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace,
                                        color = MiuixTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                        browserError?.let { err ->
                            Text(err, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.error)
                        }
                        if (signIn.pasteCallback) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { showCallbackInput = !showCallbackInput }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = if (showCallbackInput) "收起回调链接兜底" else "浏览器未自动回跳？粘贴回调链接兜底",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.primary,
                                )
                            }
                            if (showCallbackInput) {
                                NexoTextField(
                                    value = pastedCallbackUrl,
                                    onValueChange = { pastedCallbackUrl = it.take(4_096) },
                                    label = "回调链接",
                                    supportingText = "粘贴授权后跳转的完整回调链接",
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    val cancelSignInAction: () -> Unit = {
                        scope.launch {
                            EmbeddedMagpieDaemon.cancelSignIn(signIn.id)
                            activeSignIn = null; pastedCallbackUrl = ""; showCallbackInput = false
                        }
                    }
                    val openWebViewAction = {
                        val hasExisting = daemonAccounts.any { it.agent.equals(signIn.agent, ignoreCase = true) }
                        launchWebViewLogin(signIn, activeSignInTitle.ifBlank { agentDisplayName(signIn.agent) }, clearCookies = hasExisting)
                    }
                    val openExternalAction = { browserError = openProviderAccountLink(context, signIn.url) }
                    val copySecondaryAction = if (signIn.code.isNotBlank()) {
                        NexoDialogActionSpec("复制设备码", onClick = {
                            copyTextToClipboard(context, "Device Code", signIn.code)
                            busyMessage = "设备码 ${signIn.code} 已复制"
                        })
                    } else {
                        NexoDialogActionSpec("复制链接", onClick = {
                            copyTextToClipboard(context, "网关 OAuth 链接", signIn.url)
                            busyMessage = "授权链接已复制"
                        })
                    }
                    val submittingCallback = signIn.pasteCallback && showCallbackInput
                    val primaryAction = when {
                        submittingCallback -> NexoDialogActionSpec(
                            text = "提交回调",
                            enabled = pastedCallbackUrl.isNotBlank(),
                            primary = true,
                            onClick = {
                                scope.launch {
                                    runCatching { EmbeddedMagpieDaemon.submitSignInCallback(signIn.id, pastedCallbackUrl) }
                                        .onSuccess { isErrorBanner = false; busyMessage = "已提交回调，正在换取凭据…" }
                                        .onFailure { isErrorBanner = true; busyMessage = "回调提交失败：${it.message ?: "请检查链接是否完整"}" }
                                }
                            },
                        )
                        signIn.url.isNotBlank() -> NexoDialogActionSpec("内置 WebView 授权", primary = true, onClick = openWebViewAction)
                        else -> copySecondaryAction.copy(primary = signIn.code.isNotBlank())
                    }
                    val secondaryPair = when {
                        signIn.url.isBlank() -> emptyList()
                        submittingCallback -> listOf(
                            NexoDialogActionSpec("内置 WebView", onClick = openWebViewAction),
                            NexoDialogActionSpec("外部浏览器", onClick = openExternalAction),
                        )
                        else -> listOf(NexoDialogActionSpec("外部浏览器", onClick = openExternalAction), copySecondaryAction)
                    }
                    NexoDialogActionStack(primary = primaryAction, secondaryPair = secondaryPair, dismissText = "取消登录", onDismiss = cancelSignInAction)
                }
            }

            // 3. 账号别名设置弹窗（便于多号并行与路由 Pin 识别）
            val aliasTarget = editingAliasAccount
            NexoWindowDialog(
                show = aliasTarget != null,
                title = "设置账号别名",
                summary = aliasTarget?.let {
                    "${agentDisplayName(it.agent)} · ${it.user.ifBlank { it.uid }}（留空恢复默认标识）"
                },
                onDismissRequest = { if (!savingAlias) editingAliasAccount = null },
            ) {
                if (aliasTarget != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        NexoTextField(
                            value = aliasDraft,
                            onValueChange = { aliasDraft = it.take(32) },
                            label = "别名（如：主号 / 工作号 / 小号2）",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        MiuixDialogActions(
                            confirmText = if (savingAlias) "保存中…" else "保存",
                            cancelText = "取消",
                            confirmEnabled = !savingAlias,
                            cancelEnabled = !savingAlias,
                            onCancel = { editingAliasAccount = null },
                            onConfirm = {
                                savingAlias = true
                                scope.launch {
                                    try {
                                        EmbeddedMagpieDaemon.setAccountAlias(
                                            agent = aliasTarget.agent,
                                            uid = aliasTarget.uid,
                                            user = aliasTarget.user,
                                            alias = aliasDraft.trim(),
                                        )
                                        editingAliasAccount = null
                                        isErrorBanner = false
                                        busyMessage = "已更新账号别名"
                                        refreshDaemonState()
                                        runCatching { syncMagpieGatewayProvider() }
                                        runCatching { UnifiedAccountQuotaRepository.refreshMagpie(force = true) }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (err: Throwable) {
                                        isErrorBanner = true
                                        busyMessage = "保存别名失败：${err.message ?: err.javaClass.simpleName}"
                                    } finally {
                                        savingAlias = false
                                    }
                                }
                            },
                        )
                    }
                }
            }
        },
    ) {
        // 顶部旗舰 Hero 网关状态卡
        item(key = "hero-gateway") {
            MagpieHeroGatewayCard(
                online = daemonOnline,
                statusText = daemonStatusMessage,
                oauthCount = daemonAccounts.size + softwareAccounts.size,
                presetCount = daemonProviders.size,
                modelCount = syncedModelCount,
                syncing = syncingModels,
                gatewayProviderName = gatewayProvider?.name,
                pageHorizontal = pageHorizontal,
                onSyncModels = {
                    scope.launch {
                        syncingModels = true
                        isErrorBanner = false
                        busyMessage = null
                        try {
                            refreshDaemonState()
                            busyMessage = syncMagpieGatewayProvider()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (err: Throwable) {
                            isErrorBanner = true
                            busyMessage = "同步失败：${err.message ?: err.javaClass.simpleName}"
                        } finally {
                            syncingModels = false
                        }
                    }
                },
                onRestartGateway = {
                    scope.launch {
                        busyMessage = "正在重启网关内核…"
                        isErrorBanner = false
                        runCatching {
                            withContext(Dispatchers.IO) { EmbeddedMagpieDaemon.restart(context.applicationContext) }
                            refreshDaemonState()
                        }.onSuccess {
                            busyMessage = "网关反代内核已重启"
                        }.onFailure { err ->
                            isErrorBanner = true
                            busyMessage = "重启失败：${err.message}"
                        }
                    }
                },
                onOpenGatewayDetail = gatewayProvider?.let { gp -> { onOpenProvider(gp.id) } },
            )
        }

        // 操作反馈横幅
        busyMessage?.let { msg ->
            item(key = "busy-banner") {
                val bg = if (isErrorBanner) MiuixTheme.colorScheme.error.copy(alpha = 0.1f)
                else MiuixTheme.colorScheme.primary.copy(alpha = 0.09f)
                val fg = if (isErrorBanner) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.primary
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = pageHorizontal, vertical = 4.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(bg)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(msg, modifier = Modifier.weight(1f), style = MiuixTheme.textStyles.footnote1, color = fg)
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = "关闭提示",
                        tint = fg,
                        modifier = Modifier.size(16.dp).clickable { busyMessage = null },
                    )
                }
            }
        }

        // 内置 Grok 直连正在授权提示
        if (activeDirect != null && directStore != null && directState != null) {
            item(key = "pending-direct-${activeDirect.id}") {
                ProviderSection(title = activeDirect.name) {
                    ProviderAccountControls(
                        state = directState,
                        authMode = activeDirect.authMode,
                        enabled = true,
                        browserError = directBrowserError,
                        onOpenBrowser = {
                            directState.prompt?.let {
                                directBrowserError = openProviderAccountLink(context, it.authorizationUrl)
                            }
                        },
                        onManageUsage = {
                            directBrowserError = openProviderAccountLink(context, "https://chatgpt.com/codex/settings/usage")
                        },
                        onLogin = { directBrowserError = null; directStore.connectNew(activeDirect) },
                        onDisconnect = directStore::disconnect,
                        onCancel = { directStore.cancel(); pendingDirect = null },
                    )
                }
            }
        }

        // 发现 Tab 下的搜索框（与模型提供商页面 ColorOS 搜索胶囊严格对齐）
        if (selectedTab != 2) {
            item(key = "search-bar") {
                NexoInputField(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it.take(40) },
                    onSearch = {},
                    expanded = false,
                    onExpandedChange = {},
                    label = if (selectedTab == 0) "搜索国内平台" else "搜索海外账号",
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = pageHorizontal)
                        .padding(top = 6.dp, bottom = 4.dp),
                )
            }
        }

        when (selectedTab) {
            // Tab 0: 国内平台
            0 -> {
                if (filteredCNAccounts.isNotEmpty()) {
                    item(key = "cn-accounts-title") {
                        NexoSettingsSmallTitle("国内软件账号 · ${filteredCNAccounts.size}")
                    }
                    item(key = "cn-accounts-list") {
                        NexoSettingsCard(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                            insideMargin = PaddingValues(0.dp),
                        ) {
                            filteredCNAccounts.forEachIndexed { index, option ->
                                val count = daemonAccounts.count { it.agent.equals(option.agent, ignoreCase = true) }
                                MagpieBrandRow(
                                    logoRes = magpieBrandLogoRes(option.id),
                                    accent = option.accent,
                                    title = option.title,
                                    subtitle = option.summary,
                                    tagText = option.authTag,
                                    connectedCount = count,
                                    showDivider = index > 0,
                                    onClick = {
                                        scope.launch {
                                            isErrorBanner = false
                                            busyMessage = "正在发起 ${option.title} 授权…"
                                            browserError = null
                                            pastedCallbackUrl = ""
                                            showCallbackInput = false
                                            try {
                                                val started = EmbeddedMagpieDaemon.startSignIn(option.agent, option.site)
                                                activeSignIn = started
                                                activeSignInTitle = option.title
                                                busyMessage = null
                                                if (started.url.isNotBlank()) {
                                                    if (option.agent == "workbuddy-ai" || option.authTag == "浏览器") {
                                                        browserError = openProviderAccountLink(context, started.url)
                                                    } else {
                                                        launchWebViewLogin(started, option.title, clearCookies = count > 0)
                                                    }
                                                }
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (err: Throwable) {
                                                isErrorBanner = true
                                                busyMessage = "无法发起登录：${err.message ?: err.javaClass.simpleName}"
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
                item(key = "cn-title") {
                    NexoSettingsSmallTitle("国内大模型平台 · ${cnPresets.size}")
                }
                if (cnPresets.isEmpty()) {
                    item(key = "cn-empty") {
                        NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
                            BasicComponent(
                                title = if (daemonOnline) "未找到匹配的国内平台" else "等待网关内核加载国内预设",
                                summary = if (daemonOnline) "请换个关键词试试，或点击下方接入自定义国内中转站" else daemonStatusMessage,
                            )
                        }
                    }
                } else {
                    item(key = "cn-presets-list") {
                        NexoSettingsCard(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                            insideMargin = PaddingValues(0.dp),
                        ) {
                            cnPresets.forEachIndexed { index, preset ->
                                val spec = brandSpecForPreset(preset)
                                val connectedCount = daemonProviders.count { it.preset == preset.id }
                                MagpieBrandRow(
                                    logoRes = magpieBrandLogoRes(preset.id),
                                    accent = spec.accent,
                                    title = spec.displayName,
                                    subtitle = spec.tagline,
                                    tagText = if (preset.regions.size > 1) "${preset.regions.size} 节点" else "API Key",
                                    connectedCount = connectedCount,
                                    showDivider = index > 0,
                                    onClick = { openPresetDialog(preset) },
                                )
                            }
                        }
                    }
                }
                item(key = "cn-custom-relay") {
                    NexoSettingsSmallTitle("自定义服务")
                    NexoSettingsCard(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                        insideMargin = PaddingValues(0.dp),
                    ) {
                        MagpieBrandRow(
                            logoRes = null,
                            fallbackIcon = Icons.Rounded.Add,
                            accent = MiuixTheme.colorScheme.primary,
                            title = "自定义 API / 中转站",
                            subtitle = "兼容双协议，支持多 Key 轮询",
                            tagText = "自定义",
                            connectedCount = daemonProviders.count { it.preset.isBlank() },
                            showDivider = false,
                            onClick = { openCustomDialog() },
                        )
                    }
                }
            }

            // Tab 1: 海外账号
            1 -> {
                if (filteredOAuth.isNotEmpty() || showGrokOption) {
                    item(key = "global-oauth-title") {
                        NexoSettingsSmallTitle("OAuth / 设备码账号")
                    }
                    item(key = "global-oauth-list") {
                        NexoSettingsCard(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                            insideMargin = PaddingValues(0.dp),
                        ) {
                            filteredOAuth.forEachIndexed { index, option ->
                                val count = daemonAccounts.count { it.agent.equals(option.agent, ignoreCase = true) }
                                MagpieBrandRow(
                                    logoRes = magpieBrandLogoRes(option.id),
                                    accent = option.accent,
                                    title = option.title,
                                    subtitle = option.summary,
                                    tagText = option.authTag,
                                    connectedCount = count,
                                    showDivider = index > 0,
                                    onClick = {
                                        scope.launch {
                                            isErrorBanner = false
                                            busyMessage = "正在发起 ${option.title} 授权…"
                                            browserError = null
                                            pastedCallbackUrl = ""
                                            showCallbackInput = false
                                            try {
                                                val started = EmbeddedMagpieDaemon.startSignIn(option.agent, option.site)
                                                activeSignIn = started
                                                activeSignInTitle = option.title
                                                busyMessage = null
                                                if (started.url.isNotBlank()) {
                                                    browserError = openProviderAccountLink(context, started.url)
                                                }
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (err: Throwable) {
                                                isErrorBanner = true
                                                busyMessage = "无法发起登录：${err.message ?: err.javaClass.simpleName}"
                                            }
                                        }
                                    },
                                )
                            }
                            if (showGrokOption) {
                                MagpieBrandRow(
                                    logoRes = magpieBrandLogoRes("grok"),
                                    accent = Color(0xFF111827),
                                    title = "Grok · xAI",
                                    subtitle = "原生 xAI 设备码接入 Grok 订阅",
                                    tagText = "设备码",
                                    connectedCount = softwareAccounts.count { it.authMode == ProviderAuthModes.XAI_GROK },
                                    showDivider = filteredOAuth.isNotEmpty(),
                                    onClick = {
                                        val profile = ProviderConnectionProfile.XAI_GROK
                                        val used = providers.mapTo(hashSetOf()) { it.name }
                                        val name = generateSequence(1) { it + 1 }
                                            .map { String.format(Locale.getDefault(), accountNameFormat, profile.displayName, it) }
                                            .first { it !in used }
                                        pendingDirect = SoftwareAccountConnection.draft(profile, name)
                                    },
                                )
                            }
                        }
                    }
                }
                if (globalPresets.isNotEmpty()) {
                    item(key = "global-api-title") {
                        NexoSettingsSmallTitle("海外 API 与聚合平台 · ${globalPresets.size}")
                    }
                    item(key = "global-api-list") {
                        NexoSettingsCard(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                            insideMargin = PaddingValues(0.dp),
                        ) {
                            globalPresets.forEachIndexed { index, preset ->
                                val spec = brandSpecForPreset(preset)
                                MagpieBrandRow(
                                    logoRes = magpieBrandLogoRes(preset.id),
                                    accent = spec.accent,
                                    title = spec.displayName,
                                    subtitle = spec.tagline,
                                    tagText = if (preset.regions.size > 1) "${preset.regions.size} 节点" else "API Key",
                                    connectedCount = daemonProviders.count { it.preset == preset.id },
                                    showDivider = index > 0,
                                    onClick = { openPresetDialog(preset) },
                                )
                            }
                        }
                    }
                }
            }

            // Tab 2: 已接池
            2 -> {
                if (daemonProviders.isEmpty() && daemonAccounts.isEmpty() && softwareAccounts.isEmpty() && relayAccounts.isEmpty()) {
                    item(key = "pool-empty") {
                        NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp)) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                UnifiedBrandAvatar(
                                    logoRes = R.drawable.brand_logo_magpie,
                                    size = 44.dp,
                                    cornerRadius = 12.dp,
                                )
                                Text("反代账号与 Key 池为空", style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "去「国内平台」或「海外账号」接入账号后，所有通道会自动汇聚到账号网关并参与智能轮询与容灾。",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                                NexoTextButton(text = "去接入国内平台", onClick = { selectedTab = 0 })
                            }
                        }
                    }
                }

                if (daemonProviders.isNotEmpty()) {
                    item(key = "pool-key-providers-title") {
                        NexoSettingsSmallTitle("国内 / Preset Key 池（${daemonProviders.size}）")
                    }
                    item(key = "pool-key-providers") {
                        NexoSettingsCard(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                            insideMargin = PaddingValues(0.dp),
                        ) {
                            daemonProviders.forEachIndexed { index, item ->
                                if (index > 0) Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(0.6.dp).background(MiuixTheme.colorScheme.dividerLine.copy(alpha = 0.25f)))
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    UnifiedBrandAvatar(
                                        logoRes = item.preset.takeIf(String::isNotBlank)?.let(::magpieBrandLogoRes),
                                        fallbackIcon = Icons.Rounded.Key,
                                        tint = MiuixTheme.colorScheme.primary,
                                        size = 36.dp,
                                        cornerRadius = 10.dp,
                                    )
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(sanitizeGatewayLabel(item.name), style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            if (item.region.isNotBlank()) {
                                                StatusBadge(item.region, MiuixTheme.colorScheme.primary)
                                            }
                                        }
                                        Text(
                                            text = buildString {
                                                append("${item.keyCount} 个 Key")
                                                if (item.keyPreview.isNotBlank()) append(" (${item.keyPreview})")
                                                val ep = maskGatewayDisplayUrl(item.chatUrl.ifBlank { item.anthropicUrl })
                                                if (ep.isNotBlank()) append(" · ${ep.removePrefix("https://")}")
                                            },
                                            style = MiuixTheme.textStyles.footnote2,
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Switch(
                                        checked = item.enabled,
                                        onCheckedChange = { on ->
                                            scope.launch {
                                                runCatching { EmbeddedMagpieDaemon.setProviderEnabled(item.id, on) }
                                                    .onFailure { busyMessage = "切换失败：${it.message}"; isErrorBanner = true }
                                                refreshDaemonState()
                                            }
                                        },
                                    )
                                    Icon(
                                        Icons.Rounded.DeleteOutline,
                                        contentDescription = "移除通道",
                                        tint = MiuixTheme.colorScheme.error,
                                        modifier = Modifier
                                            .size(22.dp)
                                            .clickable {
                                                scope.launch {
                                                    runCatching { EmbeddedMagpieDaemon.removeProvider(item.id) }
                                                        .onSuccess {
                                                            isErrorBanner = false
                                                            busyMessage = "已移除 ${item.name}"
                                                        }
                                                        .onFailure {
                                                            isErrorBanner = true
                                                            busyMessage = "移除失败：${it.message}"
                                                        }
                                                    refreshDaemonState()
                                                }
                                            },
                                    )
                                }
                            }
                        }
                    }
                }

                if (daemonAccounts.isNotEmpty()) {
                    item(key = "pool-routing-checkin-card") {
                        MagpieRoutingAndCheckinCard(
                            routingConfig = routingConfig,
                            checkingInAll = checkingInAll,
                            refreshingQuotas = refreshingQuotas,
                            autoCheckinEnabled = autoCheckinEnabled,
                            includeGrowthTasks = includeGrowthTasks,
                            lastCheckinSummary = lastCheckinSummary,
                            checkinDay = checkinSnapshot?.day,
                            pageHorizontal = pageHorizontal,
                            onAddAccount = { selectedTab = 0 },
                            onRunAllCheckins = ::runAllCheckins,
                            onRefreshQuotas = {
                                if (refreshingQuotas) return@MagpieRoutingAndCheckinCard
                                refreshingQuotas = true
                                scope.launch {
                                    try {
                                        UnifiedAccountQuotaRepository.refreshMagpie(force = true)
                                        runCatching { EmbeddedMagpieDaemon.getCheckinStatus() }.getOrNull()?.let { checkinSnapshot = it }
                                        isErrorBanner = false
                                        busyMessage = "已刷新全部账号额度与积分"
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (err: Throwable) {
                                        isErrorBanner = true
                                        busyMessage = "刷新额度失败：${err.message ?: err.javaClass.simpleName}"
                                    } finally {
                                        refreshingQuotas = false
                                    }
                                }
                            },
                            onUpdateRouting = { next ->
                                routingConfig = next
                                scope.launch {
                                    runCatching { EmbeddedMagpieDaemon.setRoutingConfig(next) }
                                        .onSuccess { routingConfig = it }
                                        .onFailure { isErrorBanner = true; busyMessage = "路由策略保存失败：${it.message}" }
                                }
                            },
                            onToggleAutoCheckin = { enabled ->
                                autoCheckinEnabled = enabled
                                MagpieDailyCheckinScheduler.setEnabled(context, enabled)
                                isErrorBanner = false
                                busyMessage = if (enabled) "已开启每日 09:05 自动签到（GMT+8）" else "已关闭每日自动签到"
                            },
                            onToggleGrowthTasks = { enabled ->
                                includeGrowthTasks = enabled
                                MagpieDailyCheckinScheduler.setIncludeGrowthTasks(context, enabled)
                            },
                        )
                    }
                    item(key = "pool-oauth-title") {
                        NexoSettingsSmallTitle("OAuth 与国内软件账号池（${daemonAccounts.size}）")
                    }
                    item(key = "pool-oauth-list") {
                        NexoSettingsCard(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                            insideMargin = PaddingValues(0.dp),
                        ) {
                            val nowMs = System.currentTimeMillis()
                            daemonAccounts.forEachIndexed { index, account ->
                                if (index > 0) Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(0.6.dp).background(MiuixTheme.colorScheme.dividerLine.copy(alpha = 0.25f)))
                                val matchedQuota = quotaCards.firstOrNull { card ->
                                    card.provider.equals(account.agent, ignoreCase = true) &&
                                        ((account.uid.isNotBlank() && card.uid == account.uid) ||
                                            (account.user.isNotBlank() && card.user.equals(account.user, ignoreCase = true)) ||
                                            (account.pin.isNotBlank() && card.pin.equals(account.pin, ignoreCase = true)))
                                }
                                val matchedCheckin = checkinSnapshot?.records?.firstOrNull { rec ->
                                    rec.agent.equals(account.agent, ignoreCase = true) &&
                                        ((account.uid.isNotBlank() && rec.uid == account.uid) ||
                                            (account.user.isNotBlank() && rec.user.equals(account.user, ignoreCase = true)) ||
                                            (account.pin.isNotBlank() && rec.pin.equals(account.pin, ignoreCase = true)))
                                }
                                val accountKey = account.pin.ifBlank { "${account.agent}:${account.user}" }
                                val isCooldown = account.cooldownUntil > nowMs
                                MagpiePoolAccountRow(
                                    account = account,
                                    isCooldown = isCooldown,
                                    quotaCard = matchedQuota,
                                    checkinRecord = matchedCheckin,
                                    checkinBusy = checkingInAll || checkingInPin == accountKey,
                                    onEditAlias = {
                                        editingAliasAccount = account
                                        aliasDraft = account.alias
                                    },
                                    onToggleEnabled = { enabled ->
                                        scope.launch {
                                            runCatching { EmbeddedMagpieDaemon.setAccountEnabled(account.agent, account.user, enabled) }
                                                .onFailure { isErrorBanner = true; busyMessage = "切换失败：${it.message}" }
                                            refreshDaemonState()
                                            runCatching { syncMagpieGatewayProvider() }
                                        }
                                    },
                                    onRemove = {
                                        scope.launch {
                                            runCatching { EmbeddedMagpieDaemon.forgetAccount(account.agent, account.user) }
                                                .onSuccess { isErrorBanner = false; busyMessage = "已移除 ${account.displayLabel}" }
                                                .onFailure { isErrorBanner = true; busyMessage = "移除失败：${it.message}" }
                                            refreshDaemonState()
                                            runCatching { syncMagpieGatewayProvider() }
                                        }
                                    },
                                    onCheckin = { runSingleCheckin(account) },
                                )
                            }
                        }
                    }
                }

                if (softwareAccounts.isNotEmpty()) {
                    item(key = "direct-accounts") {
                        ProviderSection(title = stringResource(R.string.magpie_account_existing_heading)) {
                            for (provider in softwareAccounts) {
                                var accountTitle by remember(provider.id, provider.authMode) { mutableStateOf<String?>(null) }
                                LaunchedEffect(provider.id, provider.authMode, provider.isEnabled, refreshTrigger) {
                                    accountTitle = withContext(Dispatchers.IO) {
                                        runCatching { ProviderCredentialRepository.account(provider.id, provider.authMode) }
                                            .getOrNull()
                                            ?.takeIf { !it.needsReauthentication && it.planEnabled }
                                            ?.let { it.email ?: it.displayName.orEmpty() }
                                    }
                                }
                                val summary = when {
                                    !provider.isEnabled -> stringResource(R.string.magpie_account_disabled)
                                    accountTitle == null -> stringResource(R.string.magpie_account_reauthorize)
                                    accountTitle.isNullOrBlank() -> stringResource(
                                        R.string.magpie_account_model_count,
                                        provider.models.count { it.isEnabled },
                                    )
                                    else -> stringResource(
                                        R.string.magpie_account_named_model_count,
                                        accountTitle.orEmpty(),
                                        provider.models.count { it.isEnabled },
                                    )
                                }
                                NexoSettingsArrowPreference(
                                    title = provider.name,
                                    summary = summary,
                                    startAction = { ProviderIcon(provider) },
                                    enabled = directState?.isBusy != true,
                                    onClick = { onOpenProvider(provider.id) },
                                )
                            }
                        }
                    }
                }

                if (relayAccounts.isNotEmpty()) {
                    item(key = "legacy_relays") {
                        ProviderSection(title = stringResource(R.string.magpie_legacy_accounts)) {
                            for (provider in relayAccounts) {
                                NexoSettingsArrowPreference(
                                    title = provider.name,
                                    summary = stringResource(R.string.magpie_legacy_account_summary),
                                    startAction = { ProviderIcon(provider) },
                                    enabled = directState?.isBusy != true,
                                    onClick = { onOpenProvider(provider.id) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MagpieHeroGatewayCard(
    online: Boolean,
    statusText: String,
    oauthCount: Int,
    presetCount: Int,
    modelCount: Int,
    syncing: Boolean,
    gatewayProviderName: String?,
    pageHorizontal: Dp,
    onSyncModels: () -> Unit,
    onRestartGateway: () -> Unit,
    onOpenGatewayDetail: (() -> Unit)?,
) {
    val colors = MiuixTheme.colorScheme
    val dotAlphaState = if (online && io.github.mangi.nexo.ui.components.rememberIsForegroundAnimationActive()) {
        val pulseTransition = rememberInfiniteTransition(label = "magpie-dot")
        pulseTransition.animateFloat(
            initialValue = 0.45f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1100), RepeatMode.Reverse),
            label = "dot-alpha",
        )
    } else null
    val dotColor by animateColorAsState(
        targetValue = if (online) Color(0xFF10B981) else Color(0xFFF59E0B),
        label = "dot-color",
    )

    NexoSettingsCard(
        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.linearGradient(
                        listOf(
                            colors.primary.copy(alpha = 0.11f),
                            colors.surfaceContainer,
                        ),
                    ),
                )
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                UnifiedBrandAvatar(
                    logoRes = R.drawable.brand_logo_magpie,
                    size = 40.dp,
                    cornerRadius = 11.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("多账号反代网关", style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Bold)
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(dotColor.copy(alpha = 0.15f))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(6.dp)
                                    .graphicsLayer { alpha = if (online) dotAlphaState?.value ?: 1f else 1f }
                                    .background(dotColor, CircleShape),
                            )
                            Text(
                                text = if (online) "在线" else "启动中",
                                style = MiuixTheme.textStyles.footnote2,
                                fontWeight = FontWeight.SemiBold,
                                color = dotColor,
                            )
                        }
                    }
                    Text(
                        text = statusText,
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 2,
                    )
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HeroKpiPill("OAuth 账号", oauthCount.toString(), Modifier.weight(1f))
                HeroKpiPill("国内/Key 池", presetCount.toString(), Modifier.weight(1f))
                HeroKpiPill("已同步模型", modelCount.toString(), Modifier.weight(1f))
            }

            NexoEqualButtonRow(
                actions = listOf(
                    NexoDialogActionSpec(if (syncing) "同步中…" else "同步可用模型", enabled = !syncing, primary = true, onClick = onSyncModels),
                    NexoDialogActionSpec("重启网关", enabled = !syncing, onClick = onRestartGateway),
                ),
                buttonHeight = 42.dp,
            )

            if (gatewayProviderName != null && onOpenGatewayDetail != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.surfaceContainerHigh.copy(alpha = 0.65f))
                        .clickable(onClick = onOpenGatewayDetail)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Dns, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.primary)
                        Text(gatewayProviderName, style = MiuixTheme.textStyles.footnote1, fontWeight = FontWeight.Medium)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("管理已同步模型", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                        Icon(Icons.Rounded.ChevronRight, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.onSurfaceVariantSummary)
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroKpiPill(label: String, value: String, modifier: Modifier = Modifier) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceContainerHigh.copy(alpha = 0.72f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(value, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Bold, color = colors.onSurface)
        Text(label, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary, maxLines = 1)
    }
}

@Composable
private fun MagpieBrandRow(
    @DrawableRes logoRes: Int?,
    fallbackIcon: ImageVector = Icons.Rounded.Hub,
    accent: Color,
    title: String,
    subtitle: String,
    tagText: String,
    connectedCount: Int,
    showDivider: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        if (showDivider) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .height(0.5.dp)
                    .background(colors.dividerLine.copy(alpha = 0.24f)),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            UnifiedBrandAvatar(
                logoRes = logoRes,
                fallbackIcon = fallbackIcon,
                tint = accent,
                size = 38.dp,
                cornerRadius = 10.dp,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MiuixTheme.textStyles.body1,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (connectedCount > 0) {
                    StatusBadge("已接 $connectedCount · +添号", Color(0xFF10B981))
                } else {
                    StatusBadge(tagText, accent)
                }
                Icon(
                    Icons.Rounded.Add,
                    contentDescription = "接入",
                    tint = colors.onSurfaceVariantSummary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun StatusBadge(text: String, accent: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(accent.copy(alpha = 0.12f))
            .padding(horizontal = 7.dp, vertical = 2.5.dp),
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = accent,
            maxLines = 1,
        )
    }
}

@Composable
private fun SelectablePillChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val bg = if (selected) colors.primary.copy(alpha = 0.16f) else colors.surfaceContainerHigh
    val fg = if (selected) colors.primary else colors.onSurface
    val borderColor = if (selected) colors.primary.copy(alpha = 0.55f) else Color.Transparent
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(label, style = MiuixTheme.textStyles.footnote1, fontWeight = FontWeight.Medium, color = fg)
    }
}

private fun agentDisplayName(agent: String): String = when (agent.lowercase()) {
    "codex" -> "Codex · ChatGPT"
    "chatgpt-api" -> "ChatGPT API"
    "copilot" -> "GitHub Copilot"
    "gemini" -> "Google Gemini"
    "antigravity" -> "Antigravity"
    "claude" -> "Claude"
    "workbuddy" -> "WorkBuddy 国内版"
    "workbuddy-ai" -> "WorkBuddy 国际版"
    "trae-cn" -> "TRAE CN"
    "qoder-cn" -> "Qoder 国内版"
    "qoder" -> "Qoder 国际版"
    "qwenwork" -> "千问办公"
    "mimo-app" -> "小米 MiMo"
    "zcode" -> "智谱 ZCode"
    else -> agent
}

private fun copyTextToClipboard(context: Context, label: String, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    manager.setPrimaryClip(ClipData.newPlainText(label, text))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MagpieRoutingAndCheckinCard(
    routingConfig: MagpieRoutingConfig,
    checkingInAll: Boolean,
    refreshingQuotas: Boolean,
    autoCheckinEnabled: Boolean,
    includeGrowthTasks: Boolean,
    lastCheckinSummary: String?,
    checkinDay: String?,
    pageHorizontal: Dp,
    onAddAccount: () -> Unit,
    onRunAllCheckins: () -> Unit,
    onRefreshQuotas: () -> Unit,
    onUpdateRouting: (MagpieRoutingConfig) -> Unit,
    onToggleAutoCheckin: (Boolean) -> Unit,
    onToggleGrowthTasks: (Boolean) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    NexoSettingsCard(
        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(18.dp),
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = "多号并行路由与签到",
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = lastCheckinSummary
                            ?: checkinDay?.takeIf { it.isNotBlank() }?.let { "北京时间 $it · 同平台多号并行调度" }
                            ?: "支持同平台多号并发与每日签到",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                NexoCompactAction(
                    text = "+ 添号",
                    onClick = onAddAccount,
                )
            }

            NexoEqualButtonRow(
                actions = listOf(
                    NexoDialogActionSpec(
                        text = if (checkingInAll) "签到中…" else "一键全号签到",
                        enabled = !checkingInAll,
                        primary = true,
                        onClick = onRunAllCheckins,
                    ),
                    NexoDialogActionSpec(
                        text = if (refreshingQuotas) "刷新中…" else "刷新额度积分",
                        enabled = !refreshingQuotas,
                        onClick = onRefreshQuotas,
                    ),
                ),
                buttonHeight = 38.dp,
            )

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "同平台多号调度策略",
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurfaceVariantSummary,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val strategies = listOf(
                        MagpieRoutingConfig.STRATEGY_LEAST_INFLIGHT to "最少并发并行",
                        MagpieRoutingConfig.STRATEGY_ROUND_ROBIN to "轮询均衡",
                        MagpieRoutingConfig.STRATEGY_FILL_FIRST to "优先填满主号",
                    )
                    strategies.forEach { (id, label) ->
                        SelectablePillChip(
                            label = label,
                            selected = routingConfig.strategy == id,
                            onClick = {
                                if (routingConfig.strategy != id) {
                                    onUpdateRouting(routingConfig.copy(strategy = id))
                                }
                            },
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text("会话粘性路由", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
                    Text(
                        "同对话优先复号 · 限流自动切换",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = routingConfig.stickySession,
                    onCheckedChange = { onUpdateRouting(routingConfig.copy(stickySession = it)) },
                )
            }

            Box(Modifier.fillMaxWidth().height(0.6.dp).background(colors.dividerLine.copy(alpha = 0.22f)))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text("每日 09:05 自动签到", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
                    Text(
                        "北京时间每日一次，自动防重",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = autoCheckinEnabled,
                    onCheckedChange = onToggleAutoCheckin,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text("WorkBuddy 成长任务", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
                    Text(
                        "签到时顺带领取每日任务积分（默认关）",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = includeGrowthTasks,
                    onCheckedChange = onToggleGrowthTasks,
                )
            }
        }
    }
}

@Composable
private fun MagpiePoolAccountRow(
    account: MagpieAccountEntry,
    isCooldown: Boolean,
    quotaCard: MagpieQuotaCard?,
    checkinRecord: MagpieCheckinRecord?,
    checkinBusy: Boolean,
    onEditAlias: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onRemove: () -> Unit,
    onCheckin: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val routeStatus: Pair<String, Color>? = when {
        account.lapsed.isNotBlank() -> "需重连" to colors.error
        isCooldown -> "冷却中" to Color(0xFFF59E0B)
        account.inFlight > 0 -> "并发 ${account.inFlight}" to colors.primary
        account.active -> "当前路由" to Color(0xFF10B981)
        else -> null
    }
    val hasCheckin = account.supportsCheckin || checkinRecord != null
    val platformTitle = remember(account.agent, account.alias, account.user) {
        val base = agentDisplayName(account.agent)
        val suffix = account.alias.trim().ifBlank {
            account.user.trim().takeUnless {
                it.isBlank() || it.equals(base, ignoreCase = true) || it.equals(account.agent, ignoreCase = true)
            }.orEmpty()
        }
        val cleanSuffix = if (suffix.length > 10) "${suffix.take(8)}…" else suffix
        if (cleanSuffix.isNotBlank()) "$base · $cleanSuffix" else base
    }
    val checkinDone = checkinRecord?.outcome == "claimed" || checkinRecord?.outcome == "done"
    val checkinButtonLabel = when {
        checkinBusy -> "签到中"
        checkinDone -> {
            val bonus = if ((checkinRecord?.credit ?: 0.0) > 0.0) " +${checkinRecord!!.credit.toInt()}" else ""
            "已签$bonus"
        }
        checkinRecord?.outcome == "own-app" -> "官方端"
        checkinRecord?.outcome == "ineligible" -> "不可签"
        checkinRecord?.outcome == "failed" -> "重试"
        else -> "签到"
    }
    val checkinTint = when {
        checkinDone -> Color(0xFF10B981)
        checkinRecord?.outcome == "failed" -> colors.error
        checkinRecord?.outcome == "own-app" -> Color(0xFF6366F1)
        checkinRecord?.outcome == "ineligible" || !account.enabled -> colors.onSurfaceVariantSummary
        else -> colors.primary
    }

    val firstWin = quotaCard?.windows?.firstOrNull()
    val usedRatio = remember(firstWin) {
        when {
            firstWin == null || firstWin.unlimited -> null
            firstWin.limit > 0.0 -> (firstWin.amount / firstWin.limit).toFloat().coerceIn(0f, 1f)
            firstWin.used > 0.0 -> (firstWin.used / 100.0).toFloat().coerceIn(0f, 1f)
            else -> null
        }
    }
    val quotaText = remember(quotaCard, checkinRecord, account.plan, account.user) {
        when {
            quotaCard != null && (quotaCard.primaryLabel.isNotBlank() || quotaCard.balance.isNotBlank()) ->
                quotaCard.primaryLabel.ifBlank { quotaCard.balance }
            quotaCard != null && quotaCard.error.isNotBlank() -> "额度暂不可读"
            checkinRecord?.message?.isNotBlank() == true -> checkinRecord.message
            account.plan.isNotBlank() -> account.plan
            else -> if (account.enabled) "已接入可用" else "已停用"
        }
    }
    val quotaColor = when {
        quotaCard != null && quotaCard.error.isNotBlank() && quotaCard.primaryLabel.isBlank() -> colors.error
        quotaCard?.lowWarning == true -> Color(0xFFF59E0B)
        quotaCard != null && (quotaCard.primaryLabel.isNotBlank() || quotaCard.balance.isNotBlank()) -> colors.primary
        checkinDone -> Color(0xFF10B981)
        checkinRecord?.outcome == "failed" -> colors.error
        else -> colors.onSurfaceVariantSummary
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        // Row 1: [Icon] [Platform · ShortName (truncated)] [Edit] [Left Status Badge: 当前路由]  <--->  [Top-Right Check-in Button]
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            UnifiedBrandAvatar(
                logoRes = magpieBrandLogoRes(account.agent),
                size = 30.dp,
                cornerRadius = 8.dp,
            )
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = platformTitle,
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(
                    imageVector = Icons.Rounded.Edit,
                    contentDescription = "编辑别名",
                    tint = colors.onSurfaceVariantSummary.copy(alpha = 0.72f),
                    modifier = Modifier
                        .size(13.dp)
                        .clickable(onClick = onEditAlias),
                )
                if (routeStatus != null) {
                    StatusBadge(routeStatus.first, routeStatus.second)
                }
            }
            if (hasCheckin) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(checkinTint.copy(alpha = if (account.enabled && !checkinBusy) 0.13f else 0.08f))
                        .clickable(enabled = account.enabled && !checkinBusy, onClick = onCheckin)
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = checkinButtonLabel,
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp, lineHeight = 14.sp),
                        fontWeight = FontWeight.SemiBold,
                        color = checkinTint.copy(alpha = if (account.enabled) 1f else 0.58f),
                        maxLines = 1,
                    )
                }
            }
        }

        // Row 2: [Left: Quota text + sleek progress bar]  <--->  [Right: Switch + Delete aligned on the same baseline]
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 38.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = quotaText,
                    style = MiuixTheme.textStyles.footnote2.copy(fontFeatureSettings = "tnum"),
                    fontWeight = if (quotaCard?.primaryLabel?.isNotBlank() == true) FontWeight.Medium else FontWeight.Normal,
                    color = quotaColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (usedRatio != null) {
                    val barColor = when {
                        usedRatio >= 0.9f -> colors.error
                        usedRatio >= 0.75f -> Color(0xFFF59E0B)
                        else -> Color(0xFF10B981)
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.5.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(colors.dividerLine.copy(alpha = 0.24f)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(usedRatio.coerceAtLeast(0.03f))
                                .height(3.5.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(barColor),
                        )
                    }
                }
            }
            Switch(
                checked = account.enabled,
                onCheckedChange = onToggleEnabled,
            )
            Icon(
                imageVector = Icons.Rounded.DeleteOutline,
                contentDescription = "移除账号",
                tint = colors.error.copy(alpha = 0.88f),
                modifier = Modifier
                    .size(20.dp)
                    .clickable(onClick = onRemove),
            )
        }
    }
}
