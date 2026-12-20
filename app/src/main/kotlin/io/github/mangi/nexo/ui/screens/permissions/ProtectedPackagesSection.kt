package io.github.mangi.nexo.ui.screens.permissions

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class ProtectedPackagePreset(
    val displayName: String,
    val packageName: String,
)

internal val COMMON_FINANCIAL_PACKAGE_PRESETS: List<ProtectedPackagePreset> = listOf(
    ProtectedPackagePreset("支付宝", "com.eg.android.alipaygphone"),
    ProtectedPackagePreset("微信", "com.tencent.mm"),
    ProtectedPackagePreset("云闪付", "com.unionpay"),
    ProtectedPackagePreset("招商银行", "cmb.pb"),
    ProtectedPackagePreset("工商银行", "com.icbc"),
    ProtectedPackagePreset("建设银行", "com.chinamworld.main"),
    ProtectedPackagePreset("农业银行", "com.android.bankabc"),
    ProtectedPackagePreset("中国银行", "com.chinamworld.bocmbci"),
    ProtectedPackagePreset("京东金融", "com.jd.jrapp"),
    ProtectedPackagePreset("PayPal", "com.paypal.android.p2pmobile"),
)

private val ANDROID_PACKAGE_REGEX = Regex("""^[a-z][a-z0-9_]*(\.[a-z0-9_]+)+$""")

internal fun normalizeProtectedPackageInput(raw: String): String? {
    val normalized = raw.trim().lowercase()
    return normalized.takeIf { it.length <= 128 && ANDROID_PACKAGE_REGEX.matches(it) }
}

internal fun addProtectedPackage(current: Set<String>, rawPackage: String): Set<String>? {
    val normalized = normalizeProtectedPackageInput(rawPackage) ?: return null
    return (current + normalized).toSortedSet()
}

internal fun removeProtectedPackage(current: Set<String>, packageName: String): Set<String> {
    val normalized = packageName.trim().lowercase()
    return current.filterNot { it.trim().lowercase() == normalized }.toSortedSet()
}

private fun resolveProtectedAppLabel(context: Context, packageName: String): String {
    COMMON_FINANCIAL_PACKAGE_PRESETS.firstOrNull { it.packageName == packageName }?.let {
        return it.displayName
    }
    return runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString().trim()
    }.getOrNull()?.takeIf(String::isNotBlank) ?: packageName
}

@Composable
internal fun OptionBHardRedLinesCard() {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val redLines = remember {
        listOf(
            "支付与转账" to "金融、支付或转账类操作",
            "批量不可逆删除" to "批量文件清理、卸载应用或刷写分区",
            "主动对外社交" to "未明确要求的外发消息与公开发布",
            "隐私数据外发" to "凭证、验证码、通讯录、账单或精准定位外传",
        )
    }

    NexoSettingsGroup {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NexoIconTile(NexoIcons.Shield, tone = NexoIconTone.RISK)
            Text(
                text = "4 条安全红线始终本地确认",
                style = MiuixTheme.textStyles.body1,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = if (expanded) NexoIcons.ExpandLess else NexoIcons.ExpandMore,
                contentDescription = if (expanded) "收起" else "展开",
                modifier = Modifier.size(18.dp),
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier.fillMaxWidth(),
            ) {
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    redLines.forEach { (label, desc) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            NexoStatusPill(text = label, tone = NexoStatusTone.Danger)
                            Text(
                                text = desc,
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    Text(
                        text = "所有权限模式均强制当面确认，永不自动学习",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProtectedPackagesSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MiuixTheme.colorScheme
    val protectedPackagesFlow = remember { AgentPermissionPolicy.protectedPackagesFlow() }
    val protectedPackages by protectedPackagesFlow.collectAsStateWithLifecycle(initialValue = emptySet())
    val sortedPackages = remember(protectedPackages) {
        protectedPackages.map { it.trim().lowercase() }.filter(String::isNotEmpty).distinct().sorted()
    }
    val packageLabels = remember(context, sortedPackages) {
        sortedPackages.associateWith { pkg -> resolveProtectedAppLabel(context, pkg) }
    }
    var showAddDialog by remember { mutableStateOf(false) }
    var draftPackage by remember { mutableStateOf("") }
    var inputError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }

    fun persistPackages(next: Set<String>, okMessage: String) {
        if (saving) return
        saving = true
        feedback = null
        scope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching { AgentPermissionPolicy.setProtectedPackages(next) }.exceptionOrNull()
            }
            saving = false
            feedback = if (error == null) okMessage else "保存受保护应用名单失败，请重试"
        }
    }

    NexoSettingsSectionTitle("受保护应用")
    NexoSettingsGroup {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NexoIconTile(NexoIcons.GppGood, tone = NexoIconTone.RISK)
            Text(
                text = "支付/金融应用强制确认",
                style = MiuixTheme.textStyles.body1,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            NexoStatusPill(
                text = if (sortedPackages.isNotEmpty()) "已添加 ${sortedPackages.size}" else "内置名单",
                tone = if (sortedPackages.isNotEmpty()) NexoStatusTone.Positive else NexoStatusTone.Neutral,
            )
        }

        if (sortedPackages.isNotEmpty()) {
            sortedPackages.forEach { pkg ->
                val displayName = packageLabels[pkg] ?: pkg
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = displayName,
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    NexoIconButton(
                        onClick = {
                            persistPackages(
                                removeProtectedPackage(protectedPackages, pkg),
                                "已移除：$displayName",
                            )
                        },
                        enabled = !saving,
                        minWidth = 40.dp,
                        minHeight = 40.dp,
                    ) {
                        Icon(
                            imageVector = NexoIcons.Close,
                            contentDescription = "移除 $displayName",
                            modifier = Modifier.size(18.dp),
                            tint = colors.onSurfaceVariantActions,
                        )
                    }
                }
            }
        }

        feedback?.let { msg ->
            Text(
                text = msg,
                style = MiuixTheme.textStyles.footnote2,
                color = colors.primary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NexoCompactAction(
                text = "添加受保护应用",
                icon = NexoIcons.Add,
                enabled = !saving,
                onClick = {
                    draftPackage = ""
                    inputError = null
                    showAddDialog = true
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    NexoWindowDialog(
        show = showAddDialog,
        title = "添加受保护应用",
        summary = "点选常见应用或输入包名",
        onDismissRequest = { if (!saving) showAddDialog = false },
    ) {
        val spacing = LocalNexoThemeTokens.current.spacing
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing.chipVertical),
                verticalArrangement = Arrangement.spacedBy(spacing.chipVertical),
            ) {
                COMMON_FINANCIAL_PACKAGE_PRESETS.forEach { preset ->
                    val alreadyAdded = preset.packageName in sortedPackages
                    NexoCompactAction(
                        text = preset.displayName,
                        selected = alreadyAdded,
                        enabled = !saving,
                        onClick = {
                            if (alreadyAdded) {
                                persistPackages(
                                    removeProtectedPackage(protectedPackages, preset.packageName),
                                    "已移除：${preset.displayName}",
                                )
                            } else {
                                val updated = addProtectedPackage(protectedPackages, preset.packageName)
                                if (updated != null) {
                                    persistPackages(updated, "已加入：${preset.displayName}")
                                }
                            }
                        },
                    )
                }
            }
            NexoTextField(
                value = draftPackage,
                onValueChange = {
                    draftPackage = it.take(128)
                    inputError = null
                },
                label = "自定义应用包名",
                supportingText = "例如 com.tencent.mm",
                singleLine = true,
                enabled = !saving,
                modifier = Modifier.fillMaxWidth(),
            )
            inputError?.let { err ->
                Text(
                    text = err,
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.error,
                )
            }
            MiuixDialogActions(
                confirmText = "添加包名",
                cancelText = "完成",
                confirmEnabled = !saving && draftPackage.isNotBlank(),
                cancelEnabled = !saving,
                onCancel = { showAddDialog = false },
                onConfirm = {
                    val updated = addProtectedPackage(protectedPackages, draftPackage)
                    if (updated == null) {
                        inputError = "请输入有效包名（例如 com.example.bank）"
                    } else {
                        val added = normalizeProtectedPackageInput(draftPackage).orEmpty()
                        val label = resolveProtectedAppLabel(context, added)
                        draftPackage = ""
                        inputError = null
                        persistPackages(updated, "已加入：$label")
                        showAddDialog = false
                    }
                },
            )
        }
    }
}
