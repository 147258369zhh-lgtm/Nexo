package io.github.mangi.nexo.ui.screens.memory

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.memory.BreenoSyncState
import io.github.mangi.nexo.application.memory.MemoryWorkspaceFacade
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.screens.plugin2.LocalPlugin2Navigator
import io.github.zhh_lgtm.nexo.kernel.api.BreenoSyncPolicy
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Isolated ColorOS Breeno Memory incremental sync settings card.
 * Talks exclusively to [MemoryWorkspaceFacade] (zero direct storage references).
 */
@Composable
internal fun ColorOsBreenoSyncCard(
    onOpenSystemEnhance: (() -> Unit)? = null,
    readStateOverride: (suspend () -> BreenoSyncState)? = null,
) {
    val context = LocalContext.current.applicationContext
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val navigator = LocalPlugin2Navigator.current
    val openSystemEnhance = onOpenSystemEnhance ?: { navigator?.invoke(AppRoute.SystemEnhance); Unit }
    val facade = remember(context) { MemoryWorkspaceFacade(context) }
    val scope = rememberCoroutineScope()
    var reloadTick by remember { mutableIntStateOf(0) }
    var syncResult by remember { mutableStateOf<Result<BreenoSyncState>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(facade, reloadTick, readStateOverride) {
        syncResult = null
        syncResult = try {
            Result.success(readStateOverride?.invoke() ?: facade.readBreenoSyncState())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    val currentResult = syncResult
    if (currentResult == null || currentResult.isFailure) {
        NexoSettingsCard(
            Modifier.fillMaxWidth().padding(horizontal = pageHorizontal),
            insideMargin = PaddingValues(0.dp),
        ) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 13.dp, bottom = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    NexoIconTile(NexoIcons.Sync, tone = NexoIconTone.MEMORY, size = 34.dp, glyphSize = 18.dp, enabled = false)
                    Text(
                        text = "ColorOS 小布记忆同步",
                        modifier = Modifier.weight(1f),
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    NexoStatusPill(
                        text = if (currentResult == null) "读取中…" else "读取失败",
                        tone = if (currentResult == null) NexoStatusTone.Neutral else NexoStatusTone.Warning,
                    )
                }
                NexoHairlineDivider()
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = if (currentResult == null) {
                            "正在读取 ColorOS 小布记忆同步状态…"
                        } else {
                            "读取小布记忆同步状态失败，请重试"
                        },
                        modifier = Modifier.weight(1f),
                        style = MiuixTheme.textStyles.footnote1,
                        color = if (currentResult == null) {
                            MiuixTheme.colorScheme.onSurfaceVariantSummary
                        } else {
                            MiuixTheme.colorScheme.error
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (currentResult != null) {
                        NexoCompactAction(
                            text = "重试",
                            onClick = { reloadTick++ },
                        )
                    }
                }
            }
        }
        return
    }

    val state = currentResult.getOrThrow()
    val intervals = BreenoSyncPolicy.ALLOWED_INTERVAL_DAYS
    val selectedIntervalIndex = intervals.indexOf(state.policy.intervalDays).coerceAtLeast(0)
    val statusLabel = when {
        !state.hookEnabled -> "Hook 未启用"
        state.policy.enabled -> "每 ${state.policy.intervalDays} 天"
        else -> "仅手动"
    }
    val statusTone = when {
        !state.hookEnabled -> NexoStatusTone.Neutral
        state.policy.enabled -> NexoStatusTone.Positive
        else -> NexoStatusTone.Neutral
    }

    NexoSettingsCard(
        Modifier.fillMaxWidth().padding(horizontal = pageHorizontal),
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 13.dp, bottom = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NexoIconTile(NexoIcons.Sync, tone = NexoIconTone.MEMORY, size = 34.dp, glyphSize = 18.dp, enabled = state.hookEnabled)
                Text(
                    text = "ColorOS 小布记忆同步",
                    modifier = Modifier.weight(1f),
                    style = MiuixTheme.textStyles.body1,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                NexoStatusPill(statusLabel, tone = statusTone)
            }
            NexoHairlineDivider()
            NexoSettingsSwitchPreference(
                title = "低频增量同步小布记忆",
                checked = state.policy.enabled,
                enabled = !busy && state.hookEnabled,
                onCheckedChange = { enabled ->
                    if (busy) return@NexoSettingsSwitchPreference
                    busy = true
                    feedback = null
                    scope.launch {
                        try {
                            syncResult = Result.success(facade.updateBreenoSyncPolicy(state.policy.copy(enabled = enabled)))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            feedback = "保存小布同步策略失败，请重试"
                        } finally {
                            busy = false
                        }
                    }
                },
            )
            NexoSettingsDropdownPreference(
                title = "定时同步周期",
                items = intervals.map { "每 $it 天" },
                selectedIndex = selectedIntervalIndex,
                enabled = !busy && state.hookEnabled && state.policy.enabled,
                onSelectedIndexChange = { idx ->
                    val days = intervals.getOrNull(idx) ?: return@NexoSettingsDropdownPreference
                    if (busy) return@NexoSettingsDropdownPreference
                    busy = true
                    feedback = null
                    scope.launch {
                        try {
                            syncResult = Result.success(facade.updateBreenoSyncPolicy(state.policy.copy(intervalDays = days)))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            feedback = "更新同步周期失败，请重试"
                        } finally {
                            busy = false
                        }
                    }
                },
            )
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val lastTime = if (state.cursor.lastSyncAtMs > 0L) {
                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(state.cursor.lastSyncAtMs))
                } else "尚未同步"
                Text(
                    text = "状态：${state.lastStatus.ifBlank { "尚未同步" }} · 累计 ${state.cursor.totalSyncedCount} 条 · 上次 $lastTime",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                if (!state.hookEnabled) {
                    Text(
                        text = "请先在系统增强开启小布同步 Hook",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                val errText = feedback ?: state.lastError.takeIf(String::isNotBlank)
                if (errText != null) {
                    Text(
                        text = errText,
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.error,
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!state.hookEnabled) {
                        NexoCompactAction(
                            text = "前往系统增强开启 Hook",
                            onClick = openSystemEnhance,
                        )
                    } else {
                        NexoCompactAction(
                            text = if (busy) "正在同步…" else "立即增量同步",
                            enabled = !busy,
                            onClick = {
                                if (busy) return@NexoCompactAction
                                busy = true
                                feedback = null
                                scope.launch {
                                    try {
                                        val (_, nextState) = facade.triggerBreenoManualSync()
                                        syncResult = Result.success(nextState)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        feedback = "手动同步失败，请确认小布记忆作用域已启用"
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}
