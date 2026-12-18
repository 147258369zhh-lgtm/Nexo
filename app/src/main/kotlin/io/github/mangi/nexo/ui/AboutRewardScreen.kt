package io.github.mangi.nexo.ui

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.BuildConfig
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.device.DeviceRuntimeSnapshot
import io.github.mangi.nexo.data.RewardImageSaver
import io.github.mangi.nexo.data.update.AppLatestRelease
import io.github.mangi.nexo.data.update.AppUpdateChecker
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.components.nexoCardSurface
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.mangi.nexo.ui.model.DeviceRuntimeUi
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin

/** Routed About, update check, device/runtime diagnostics, and sponsorship page (`AppRoute.About`). */
@Composable
internal fun AboutRouteScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val coroutineScope = rememberCoroutineScope()
    val appVersionName = BuildConfig.VERSION_NAME
    val appVersionSummary = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
    var checkingUpdate by remember { mutableStateOf(false) }
    var availableUpdate by remember { mutableStateOf<AppLatestRelease?>(null) }
    var showLogs by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var showThanks by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    if (showThanks) {
        AcknowledgementsWall(onBack = { showThanks = false })
        return
    }
    if (showLogs) {
        RecentRunReportScreen(onBack = { showLogs = false })
        return
    }

    val runtimeInfo by produceState<DeviceRuntimeUi?>(initialValue = null, appContext) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val snapshot = DeviceRuntimeSnapshot.capture(appContext)
                DeviceRuntimeUi(
                    androidVersion = appContext.getString(R.string.compat_os_version, snapshot.androidRelease, snapshot.sdkInt),
                    device = "${snapshot.manufacturer} · ${snapshot.model}",
                    systemBuild = appContext.getString(R.string.compat_system_build, snapshot.systemBuild),
                    mode = appContext.getString(
                        if (snapshot.root.isGranted) R.string.compat_mode_root else R.string.compat_mode_standard,
                        snapshot.targetSdkInt,
                    ),
                )
            }.getOrNull()
        }
    }

    val openUrl: (String) -> Unit = { url ->
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }
    val openQqGroup: () -> Unit = {
        val qqIntent = Intent(Intent.ACTION_VIEW, qqGroupInviteUri("1107693849"))
        val failed = runCatching { context.startActivity(qqIntent) }.isFailure
        if (failed) {
            context.getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.ui_about_join_qq_group), "1107693849"))
            Toast.makeText(context, context.getString(R.string.ui_about_qq_group_copied, "1107693849"), Toast.LENGTH_LONG).show()
        }
    }
    val checkForUpdate: () -> Unit = {
        if (!checkingUpdate) {
            checkingUpdate = true
            coroutineScope.launch {
                val release = runCatching {
                    withContext(Dispatchers.IO) { AppUpdateChecker.fetchLatest() }
                }.getOrNull()
                checkingUpdate = false
                when {
                    release == null -> Toast.makeText(
                        appContext,
                        context.getString(R.string.ui_update_check_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                    AppUpdateChecker.isNewer(release.version, appVersionName) -> availableUpdate = release
                    else -> Toast.makeText(
                        appContext,
                        context.getString(R.string.ui_update_already_latest),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    AboutRewardScreen(
        version = appVersionSummary,
        checkingUpdate = checkingUpdate,
        onCheckUpdate = checkForUpdate,
        onFeedback = { openUrl("https://github.com/147258369zhh-lgtm/Nexo/issues") },
        onQqGroup = openQqGroup,
        onOpenLogs = { showLogs = true },
        onOpenThanks = { showThanks = true },
        onBack = onBack,
        runtimeInfo = runtimeInfo,
        handleSystemBack = false,
    )

    availableUpdate?.let { update ->
        WindowDialog(
            show = true,
            title = stringResource(R.string.ui_update_available_title),
            summary = stringResource(R.string.ui_update_available_message, update.version, appVersionName),
            onDismissRequest = { availableUpdate = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.ui_update_go_download),
                onCancel = { availableUpdate = null },
                onConfirm = {
                    availableUpdate = null
                    openUrl(update.url)
                },
            )
        }
    }
}

@Composable
internal fun AboutRewardScreen(
    version: String,
    checkingUpdate: Boolean,
    onCheckUpdate: () -> Unit,
    onFeedback: () -> Unit,
    onQqGroup: () -> Unit,
    onBack: () -> Unit,
    runtimeInfo: DeviceRuntimeUi? = null,
    handleSystemBack: Boolean = true,
    onOpenLogs: (() -> Unit)? = null,
    onOpenThanks: (() -> Unit)? = null,
) {
    if (handleSystemBack) {
        EntryBackHandler(onBack = onBack)
    }
    MiuixScaffoldPage(title = stringResource(R.string.ui_about_bed172), onBack = onBack) {
        item(key = "about_details") {
            NexoSettingsGroup {
                BasicComponent(
                    title = stringResource(R.string.ui_about_version_title),
                    summary = version,
                    startAction = { NexoIconTile(Icons.Rounded.Info, accentColor = Color(0xFF3478F6)) },
                )
                NexoSettingsArrowPreference(
                    title = stringResource(R.string.ui_about_update_title),
                    summary = if (checkingUpdate) stringResource(R.string.ui_about_update_checking) else null,
                    enabled = !checkingUpdate,
                    onClick = onCheckUpdate,
                    startAction = { NexoIconTile(Icons.Rounded.SystemUpdate, accentColor = Color(0xFF26AD60)) },
                )
                if (onOpenThanks != null) NexoSettingsArrowPreference(
                    title = stringResource(R.string.about_wall_title),
                    onClick = onOpenThanks,
                    startAction = { NexoIconTile(Icons.Rounded.AutoAwesome, accentColor = Color(0xFF7256DA)) },
                )
                if (onOpenLogs != null) NexoSettingsArrowPreference(
                    title = stringResource(R.string.about_recent_logs),
                    onClick = onOpenLogs,
                    startAction = { NexoIconTile(Icons.Rounded.ReceiptLong, tone = io.github.mangi.nexo.ui.components.NexoIconTone.TOOL) },
                )
                NexoSettingsArrowPreference(
                    title = stringResource(R.string.ui_about_feedback_title),
                    onClick = onFeedback,
                    startAction = { NexoIconTile(Icons.Rounded.BugReport, accentColor = Color(0xFFF28A26)) },
                )
                NexoSettingsArrowPreference(
                    title = stringResource(R.string.ui_about_join_qq_group),
                    summary = stringResource(R.string.ui_about_qq_group_number, "1107693849"),
                    onClick = onQqGroup,
                    startAction = { NexoIconTile(Icons.Rounded.Forum, accentColor = Color(0xFF3478F6)) },
                )
            }
        }
        runtimeInfo?.let { runtime ->
            item(key = "about_runtime_environment") {
                NexoSettingsSectionTitle(stringResource(R.string.compat_environment_title))
                NexoSettingsGroup {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text(
                            text = runtime.androidVersion,
                            style = MiuixTheme.textStyles.headline1,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = runtime.device,
                            style = MiuixTheme.textStyles.body2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = runtime.mode,
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = runtime.systemBuild,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        item(key = "about_reward") {
            NexoSettingsSectionTitle(stringResource(R.string.about_reward_title))
            RewardCard()
        }
        if (BuildConfig.DEBUG) {
            item(key = "about_debug_diagnostics") {
                NexoSettingsSectionTitle("调试诊断")
                DebugDiagnosticsCard()
            }
        }
    }
}

@Composable
private fun RewardCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val skin = LocalNexoDesignTokens.current.skin
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val colors = MiuixTheme.colorScheme
    val density = LocalDensity.current
    var angle by remember { mutableFloatStateOf(0f) }
    var snapJob by remember { mutableStateOf<Job?>(null) }
    var saving by remember { mutableStateOf(false) }
    var animationsEnabled by remember { mutableStateOf(ValueAnimator.areAnimatorsEnabled()) }
    DisposableEffect(context) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { animationsEnabled = ValueAnimator.areAnimatorsEnabled() }
        }
        context.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { context.contentResolver.unregisterContentObserver(observer); snapJob?.cancel() }
    }
    val normalized = ((angle % 360f) + 360f) % 360f
    val back = normalized > 90f && normalized < 270f
    val faceLabel = stringResource(if (back) R.string.about_reward_alipay else R.string.about_reward_wechat)
    val saveLabel = stringResource(R.string.about_reward_save)
    val flipLabel = stringResource(R.string.about_reward_flip)
    fun settle(target: Float) {
        snapJob?.cancel()
        snapJob = scope.launch {
            if (animationsEnabled) animate(angle, target, animationSpec = tween(240)) { value, _ -> angle = value }
            else angle = target
            angle = ((target % 360f) + 360f) % 360f
        }
    }
    fun saveFace() {
        if (saving) return
        val resource = if (back) R.raw.alipay_reward_qr else R.raw.wechat_reward_qr
        val name = if (back) "Nexo-Alipay-${System.currentTimeMillis()}.jpg" else "Nexo-WeChat-${System.currentTimeMillis()}.png"
        val mime = if (back) "image/jpeg" else "image/png"
        saving = true
        scope.launch {
            try {
                RewardImageSaver.save(context.applicationContext, resource, name, mime)
                Toast.makeText(context, R.string.about_reward_saved, Toast.LENGTH_SHORT).show()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                Toast.makeText(context, R.string.about_reward_save_failed, Toast.LENGTH_LONG).show()
            } finally { saving = false }
        }
    }
    val saveCurrentFace by rememberUpdatedState<() -> Unit>({ saveFace() })
    val settleCurrent by rememberUpdatedState<(Float) -> Unit>({ settle(it) })
    Column(
        Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            NexoIconTile(Icons.Rounded.Favorite, accentColor = if (back) Color(0xFF1677FF) else Color(0xFF07C160))
            Text(faceLabel, style = MiuixTheme.textStyles.title3, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(
            stringResource(R.string.about_reward_thanks),
            style = MiuixTheme.textStyles.footnote1,
            color = colors.onSurfaceVariantSummary,
        )
        BoxWithConstraints(
            Modifier.widthIn(max = 320.dp).fillMaxWidth().height(350.dp)
                .semantics {
                    stateDescription = faceLabel
                    customActions = listOf(
                        CustomAccessibilityAction(saveLabel) { saveFace(); true },
                        CustomAccessibilityAction(flipLabel) { settle(round(angle / 180f) * 180f + 180f); true },
                    )
                }
                .pointerInput(Unit) { detectTapGestures(onLongPress = { saveCurrentFace() }) }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { snapJob?.cancel() },
                        onDragEnd = { settleCurrent(round(angle / 180f) * 180f) },
                        onDragCancel = { settleCurrent(round(angle / 180f) * 180f) },
                    ) { change, delta ->
                        change.consume()
                        angle += delta / size.width.coerceAtLeast(1) * 360f
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val shape = smoothShape(22.dp)
            val radians = Math.toRadians(angle.toDouble())
            val widthPx = with(density) { maxWidth.toPx() }
            Box(
                Modifier.width(4.dp).height(330.dp).graphicsLayer {
                    rotationY = angle - 90f
                    translationX = (cos(radians) * widthPx * 0.5).toFloat()
                    cameraDistance = 12f * density.density
                }.background(Brush.horizontalGradient(listOf(Color(0xFFADB5BE), Color(0xFFEFF2F5), Color(0xFFABB3BC)))),
            )
            Box(
                Modifier.fillMaxSize().padding(vertical = 10.dp).graphicsLayer {
                    rotationY = angle
                    cameraDistance = 12f * density.density
                    translationX = (sin(radians) * 2f * density.density).toFloat()
                }.shadow(if (skin.isGlass) 9.dp else 5.dp, shape)
                    .nexoCardSurface(cornerRadius = 22.dp)
                    .clip(shape).background(if (skin.isGlass) colors.surfaceContainer.copy(alpha = 0.9f) else colors.surfaceContainer)
                    .padding(12.dp),
            ) {
                Box(
                    Modifier.fillMaxSize().graphicsLayer { rotationY = if (back) 180f else 0f }
                        .clip(smoothShape(10.dp)).background(Color.White).padding(8.dp),
                ) {
                    Image(
                        painterResource(if (back) R.drawable.alipay_reward_display else R.drawable.wechat_reward_display),
                        contentDescription = faceLabel,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        Text(
            stringResource(R.string.about_reward_gesture),
            style = MiuixTheme.textStyles.footnote1,
            color = colors.onSurfaceVariantSummary,
        )
        Row(
            Modifier.widthIn(max = 320.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TextButton(
                text = flipLabel,
                onClick = { settle(round(angle / 180f) * 180f + 180f) },
                modifier = Modifier.weight(1f),
            )
            TextButton(
                text = if (saving) stringResource(R.string.about_reward_saving) else saveLabel,
                enabled = !saving,
                onClick = { saveFace() },
                modifier = Modifier.weight(1f),
            )
        }
    }
}
