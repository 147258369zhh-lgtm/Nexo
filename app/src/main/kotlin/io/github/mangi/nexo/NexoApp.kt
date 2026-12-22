package io.github.mangi.nexo

import io.github.mangi.nexo.agent.device.LocalNetworkPermission
import io.github.mangi.nexo.agent.voice.SpeechOssUpload
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntime
import android.app.Application
import androidx.core.os.trace
import android.content.ComponentCallbacks2
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import io.github.mangi.nexo.appBrowserSessions
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.accessibility.RootAccessibilityRecovery
import io.github.mangi.nexo.agent.terminal.AppTerminalHost
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.agent.virtualdisplay.AppVirtualDisplayHost
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.config.HookPreferences
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.StartupFirstFrame
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.fork.conversations.ConversationArchiveScheduler
import io.github.mangi.nexo.fork.conversations.ConversationExtensionRepository
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.tasks.AgentTaskWorkScheduler
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.AppearanceSettingsRepository
import io.github.mangi.nexo.data.repository.NexoFullBackupArchive
import io.github.mangi.nexo.data.repository.McpServerRepository
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentSettingsRepository
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.agent.runtime.AgentRunMetricsStore
import io.github.mangi.nexo.agent.model.LiteRtLmRuntimeManager
import io.github.mangi.nexo.agent.model.LlamaCppRuntimeManager
import io.github.mangi.nexo.agent.model.MnnRuntimeManager
import io.github.mangi.nexo.ui.app.PredictiveBackController
import io.github.mangi.nexo.ui.app.EnhancementSettingsHistory
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 模块 UI 进程的 Application。
 *
 * 在进程启动时注册 [XposedServiceHelper] 监听器，框架会通过 XposedProvider 推送 binder，
 * 随后 UI 即可拿到 [XposedService] 写入 RemotePreferences，跨进程同步到各 hook 进程。
 *
 * UI 侧通过 [XposedService] 写入 RemotePreferences。
 */
class NexoApp : Application(), XposedServiceHelper.OnServiceListener, androidx.work.Configuration.Provider {

    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder()
            .build()

    internal val applicationScope = io.github.mangi.nexo.agent.runtime.AppScope()
    private val servicePreferencesMutex = Mutex()

    interface ServiceStateListener {
        fun onServiceStateChanged(service: XposedService?)
    }

    override fun onCreate() {
        super.onCreate()
        trace("Nexo/application initialization") { initializeProcess() }
    }

    override fun onTerminate() {
        applicationScope.cancel()
        io.github.mangi.nexo.agent.terminal.NexoLocalAdbBridgeServer.stopForProcess()
        io.github.mangi.nexo.agent.model.EmbeddedMagpieDaemon.stop()
        io.github.mangi.nexo.agent.network.NexoGlobalTailscaleManager.stopIfInitialized()
        super.onTerminate()
    }

    private fun initializeProcess() {
        if (!android.os.Process.isApplicationUid(android.os.Process.myUid())) return
        if (AppProcessPolicy.isPluginLoginProcess(Application.getProcessName(), packageName)) {
            // Must precede CookieManager, WebStorage, or any WebView initialization.
            android.webkit.WebView.setDataDirectorySuffix("nexo_plugin_login")
            return
        }
        io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge.initHostContext(this)
        VirtualDisplayController.bind(AppVirtualDisplayHost)
        if (AppProcessPolicy.isLightweightIsolatedProcess(Application.getProcessName(), packageName)) return
        io.github.mangi.nexo.core.RuntimeThemeHost.notifyUser = { message, long ->
            io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice.show(
                this, message, if (long) io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice.LONG
                else io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice.SHORT,
            )
        }
        io.github.mangi.nexo.core.RuntimeThemeHost.notifyOverlay = { message ->
            io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice.showOverlay(this, message)
        }
        io.github.mangi.nexo.core.RuntimeThemeHost.install { appearance, content ->
            io.github.mangi.nexo.ui.app.AgentAppTheme(appearance, applyInterfaceScale = false, content = content)
        }
        io.github.mangi.nexo.agent.runtime.RuntimeOverlayViewFactory.install(
            io.github.mangi.nexo.ui.app.ComposeRuntimeOverlayViewFactory,
        )
        io.github.mangi.nexo.agent.voice.AssistantOverlayViewFactory.install(
            io.github.mangi.nexo.ui.voice.assistant.ComposeAssistantOverlayViewFactory,
        )
        io.github.mangi.nexo.application.approval.PendingApprovalInboxService.bindRunGatewayProvider { ctx ->
            io.github.mangi.nexo.agent.runtime.runtimeGateway(ctx)
        }
        val fullRuntime = AppProcessPolicy.shouldInitializeFullRuntime(
            Application.getProcessName(),
            packageName,
        )
        // Full archive restores replace Room/DataStore files and therefore must happen before any
        // database handle or preference store is opened. A failed apply rolls back synchronously.
        if (fullRuntime) {
            io.github.mangi.nexo.agent.approval.ApprovalPreferenceStorage.open = { context ->
                io.github.mangi.nexo.storage.MigratedPreferences.open(context, "nexo_execution_approval_v1")
            }
            io.github.mangi.nexo.data.repository.ProviderConnectionHealthStore.openStorage = { context ->
                io.github.mangi.nexo.storage.MigratedPreferences.open(context, "provider_connection_health")
            }
            runCatching {
                if (NexoFullBackupArchive.applyPendingRestore(this@NexoApp)) {
                    runCatching {
                        val settings = io.github.mangi.nexo.data.repository.AutoBackupStore.read(this@NexoApp)
                        io.github.mangi.nexo.data.repository.AutoBackupStore.save(this@NexoApp, settings.copy(enabled = false, tree = ""))
                        // The backup password is wrapped by this installation's Keystore and cannot migrate.
                        io.github.mangi.nexo.data.repository.AutoBackupPassword.save(this@NexoApp, "")
                        io.github.mangi.nexo.data.repository.AutoBackupStore.status(this@NexoApp, "恢复后请重新选择备份目录")
                    }.onFailure { error ->
                        AndroidAgentLogger.warn(
                            "Automatic backup settings could not be reset after restore: type=${error.safeLogType()}",
                        )
                    }
                }
            }
                .onFailure { error ->
                    AndroidAgentLogger.error(
                        "Nexo full backup startup restore failed: type=${error.safeLogType()}",
                    )
                }

        }
        Prefs.initLocal(this)
        TerminalRuntime.bind(AppTerminalHost)
        io.github.mangi.nexo.agent.model.AgentHttpClient.initialize(this, io.github.mangi.nexo.R.string.compat_lan_connection_permission) {
            LocalNetworkPermission.accessState(it) == LocalNetworkPermission.AccessState.DENIED
        }
        if (!fullRuntime) return
        io.github.mangi.nexo.agent.browser.BrowserFaviconStore.bindTransport {
            io.github.mangi.nexo.agent.network.NexoHttpClient.forScope(
                io.github.mangi.nexo.agent.network.TailscaleTrafficScope.BROWSER,
            )
        }
        applicationScope.launch {
            runStartupStep("Tailscale initialization unavailable") {
                io.github.mangi.nexo.agent.network.NexoGlobalTailscaleManager.get(this@NexoApp).startIfEnabled()
            }
        }
        io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore.initialize(this)
        io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore.registerSyncHook { limits ->
            io.github.zhh_lgtm.nexo.run.SubagentConcurrencyGate.shared.setLimit(limits.subagentGlobalMaxConcurrency)
            io.github.mangi.nexo.agent.model.ModelRequestRetry.configuredDefaultMaxRetries = limits.modelMaxRetries
            io.github.mangi.nexo.agent.media.configureAgentImageByteLimit(
                (limits.imageSingleMaxMb.toLong() * 1024L * 1024L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            )
            io.github.mangi.nexo.agent.browser.AgentBrowserSession.configureLimits(
                maxTabs = limits.browserMaxTabs,
                navigationTimeoutMs = limits.browserNavTimeoutSeconds.toLong() * 1_000L,
                maxDownloadBytes = limits.browserDownloadMaxMb.toLong() * 1024L * 1024L,
            )
            io.github.zhh_lgtm.nexo.run.AgentRunBudgets.configureInteractiveGoal(
                io.github.mangi.nexo.agent.runtime.RunBudgetPolicy.goal(limits),
            )
        }
        // Voice/recognition processes are system bridges; native speech is owned by the main
        // overlay, input and playback services. Do not open another catalog/crash journal there.
        RootAccess.initialize(this)
        AppProcessPolicy.requireMainProcess(this)
        applicationScope.launch(Dispatchers.IO) {
            runStartupStep("Preference migration unavailable", errorLevel = true) {
                // First access still migrates individual stores on demand.
                StartupFirstFrame.optional("Nexo/preference migration") {
                    io.github.mangi.nexo.storage.MigratedPreferences.migrateAll(this@NexoApp)
                }
            }
        }
        applicationScope.launch(Dispatchers.IO) {
            io.github.mangi.nexo.core.StoragePressure.warnings.collect { warning ->
                io.github.mangi.nexo.core.AndroidAgentLogger.warn(warning.message)
            }
        }
        io.github.mangi.nexo.agent.model.EmbeddedMagpieDaemon.initialize(this)
        SettingsDataStore.init(this)
        applicationScope.launch {
            val predictiveBackEnabled = runCatching {
                AppearanceSettingsRepository.settings().predictiveBackEnabled
            }.getOrElse { error ->
                if (error is kotlinx.coroutines.CancellationException) throw error
                AndroidAgentLogger.warn("Startup appearance read unavailable: type=${error.safeLogType()}")
                true
            }
            PredictiveBackController.apply(applicationInfo, predictiveBackEnabled)
        }
        io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling.initialize(this)
        AgentRunMetricsStore.init(this)
        applicationScope.launch {
            runStartupStep("Abandoned run reconciliation unavailable") {
                val runDatabase = io.github.mangi.nexo.storage.DatabaseRegistry.RUN_DB_NAME
                if (getDatabasePath(runDatabase).isFile) {
                    io.github.mangi.nexo.agent.runtime.AgentRuntimeService.reconcileAbandoned(this@NexoApp)
                }
            }
            runStartupStep("Retired database cleanup unavailable") {
                StartupFirstFrame.optional("Nexo/retired database cleanup") {
                    val removed = io.github.mangi.nexo.storage.DatabaseRegistry.cleanupRetiredDatabases(this@NexoApp)
                    if (removed > 0) AndroidAgentLogger.info("Retired pre-consolidation databases cleaned up: count=$removed")
                }
            }
        }
        applicationScope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(60_000L)
            while (true) {
                var retrySoon = false
                runStartupStep("Checkpoint maintenance unavailable") {
                    StartupFirstFrame.optional("Nexo/checkpoint maintenance") {
                        if (getDatabasePath(io.github.mangi.nexo.storage.DatabaseRegistry.RUN_DB_NAME).isFile) {
                            val store = io.github.mangi.nexo.data.repository.NexoExecutionStore.get(this@NexoApp)
                            retrySoon = store.pruneExpiredCheckpoints() > 0 || !store.checkpointWalIfIdle()
                        }
                    }
                }
                kotlinx.coroutines.delay(if (retrySoon) 60_000L else 6 * 60 * 60_000L)
            }
        }
        applicationScope.launch {
            try { io.github.mangi.nexo.data.repository.ConversationBranchSetupCoordinator.recoverPending(this@NexoApp) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { AndroidAgentLogger.warn("Branch settings recovery unavailable: type=${failure.safeLogType()}") }
        }
        applicationScope.launch {
            try {
                StartupFirstFrame.optional("Nexo/conversation archive schedule") {
                    ConversationArchiveScheduler.sync(
                        context = this@NexoApp,
                        settings = ConversationExtensionRepository.archiveSettings(this@NexoApp),
                    )
                }
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                AndroidAgentLogger.warn(
                    "Nexo conversation archive scheduler unavailable: type=${error.safeLogType()}"
                )
            }
        }
        AgentMemoryRepository.init(this)
        io.github.mangi.nexo.agent.memory.MemoryReviewRepository.bindContext(this)
        io.github.mangi.nexo.agent.memory.MemoryEmbeddingRegistry.installDefault(this)
        ProviderRepository.init(this)
        // Bind only the context on the first frame. Reading the local-model catalog is deferred
        // below because it parses JSON and may repair/write index metadata.
        io.github.mangi.nexo.agent.model.NexoLocalEngines.bind(
            this,
            io.github.mangi.nexo.data.repository.LocalModelRepository,
            io.github.mangi.nexo.agent.model.LocalModelNativeCrashGuard,
            { io.github.mangi.nexo.data.repository.LocalModelPerformanceMonitor.capture(it) },
            LocalSpeechRuntime::releaseForMemory,
        )
        io.github.mangi.nexo.agent.voice.LocalSpeechRuntime.bindHost(io.github.mangi.nexo.agent.voice.AppLocalSpeechHost)
        val portableSecretsRestore = applicationScope.launch {
            runStartupStep("Nexo portable backup credential restore failed", errorLevel = true) {
                NexoFullBackupArchive.restorePortableSecretsAfterStartup(this@NexoApp)
            }
        }
        val runtimeInitialization = applicationScope.launch {
            runStartupStep("Linux environment initialization unavailable") {
                LinuxEnvironmentSettingsRepository.initialize(this@NexoApp)
            }
            runStartupStep("Nexo local speech initialization unavailable") {
                LocalSpeechRuntime.initialize(this@NexoApp)
            }
            runStartupStep("Nexo terminal runtime initialization unavailable") {
                AppTerminalHost.initialize(this@NexoApp)
            }
            runStartupStep("Nexo plugin subprocess runner binding unavailable") {
                val plugins = io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager.get(this@NexoApp)
                plugins.bindUbuntuSubprocessRunner {
                    io.github.mangi.nexo.agent.terminal.DefaultUbuntuSubprocessRunner(this@NexoApp)
                }
                plugins.watcherProposalEmitter = io.github.mangi.nexo.fork.tasks.ProactiveProposalRepository
                    .pluginWatcherEmitter(this@NexoApp, applicationScope)
            }
            runStartupStep("Nexo CLI bridge registration unavailable") {
                io.github.mangi.nexo.agent.cli.NexoCliBridgeRegistryImpl.shared.apply {
                    register(
                        io.github.mangi.nexo.agent.plugin2.Plugin2CliBridgeHandler(
                            context = this@NexoApp,
                            runtimeManagerProvider = { io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager.get(this@NexoApp) },
                            pageInspector = { ctx, args ->
                                org.json.JSONObject(io.github.mangi.nexo.agent.plugin2.Plugin2PageInspector.inspect(ctx, args).content)
                            },
                        ),
                    )
                    register(io.github.mangi.nexo.agent.skill.SkillCliBridgeHandler(
                        this@NexoApp, io.github.mangi.nexo.agent.skill.SkillEvolutionEngine,
                    ))
                    register(
                        io.github.mangi.nexo.agent.cli.NexoCliHostSuperpowers.wrapMcpHandlerWithCall(
                            this@NexoApp,
                            io.github.mangi.nexo.agent.capability.UnifiedCapabilityBusRegistry.cliBridgeHandler(io.github.mangi.nexo.agent.capability.appCapabilityBus(this@NexoApp)),
                        ),
                    )
                    io.github.mangi.nexo.agent.cli.NexoCliHostSuperpowers.registerAll(this@NexoApp, this)
                }
            }
            runStartupStep("Nexo root accessibility recovery initialization unavailable") {
                RootAccessibilityRecovery.initialize(this@NexoApp)
            }
        }
        applicationScope.launch {
            StartupFirstFrame.optional("Nexo/LiteRT manager") {
                runStartupStep("LiteRT local model manager initialization unavailable") {
                    LiteRtLmRuntimeManager.initialize(this@NexoApp)
                }
            }
            StartupFirstFrame.optional("Nexo/GGUF manager") {
                runStartupStep("GGUF local model manager initialization unavailable") {
                    LlamaCppRuntimeManager.initialize(this@NexoApp)
                }
            }
            StartupFirstFrame.optional("Nexo/MNN manager") {
                runStartupStep("MNN local model manager initialization unavailable") {
                    MnnRuntimeManager.initialize(this@NexoApp)
                }
            }
        }
        applicationScope.launch {
            // Reattach to existing jobs; never wait for UI idleness to recover a deadline.
            runtimeInitialization.join()
            runStartupStep("Terminal job recovery unavailable") {
                AppTerminalHost.backgroundJobs(this@NexoApp).resume()
            }
            runStartupStep("Local catalog reconciliation unavailable") {
                StartupFirstFrame.optional("Nexo/reconcile local catalog") {
                    io.github.mangi.nexo.data.repository.LocalModelRepository.refresh()
                }
            }
            runStartupStep("Shared Linux rootfs SELinux repair unavailable") {
                StartupFirstFrame.optional("Nexo/repair linux rootfs selinux") {
                    io.github.mangi.nexo.agent.terminal.UbuntuEnvironmentInstaller
                        .repairLegacySharedRootfsSelinuxIfNeeded(this@NexoApp)
                }
            }
        }
        McpServerRepository.init(this)
        applicationScope.launch {
            portableSecretsRestore.join()
            runStartupStep("MCP authorization recovery unavailable") {
                io.github.mangi.nexo.agent.mcp.McpOAuthAndroidFlow.restore(this@NexoApp)
            }
        }
        // Sequence startup dependencies so restored credentials and runtime bridges
        // (terminal, plugin subprocess runner, CLI handlers) are ready
        // before automation monitoring, deadline recovery, or meeting recovery starts.
        applicationScope.launch {
            runOrderedStartupBarrier(
                awaitPrerequisites = {
                    portableSecretsRestore.join()
                    runtimeInitialization.join()
                },
                onReady = {
                    runStartupStep("Nexo task deadline refresh unavailable") {
                        AgentTaskWorkScheduler.refreshNextDeadline(this@NexoApp)
                    }
                    runStartupStep("Automation monitor restore unavailable") {
                        io.github.mangi.nexo.fork.tasks.AutomationMonitorService.restoreIfEnabled(this@NexoApp)
                    }
                    runStartupStep("Meeting interrupted-run recovery failed") {
                        MeetingRepository.recoverInterruptedRuns(this@NexoApp)
                    }
                },
            )
        }
        XposedServiceHelper.registerListener(this)
        io.github.mangi.nexo.agent.memory.AppForegroundState.install(this)
        // Non-interactive maintenance must not compete with restoring the first conversation.
        // Existing scheduled work is left intact; automation deadlines and credential restore stay eager.
        applicationScope.launch {
            portableSecretsRestore.join()
            runtimeInitialization.join()
            runStartupStep("Nexo task scheduler unavailable") {
                StartupFirstFrame.optional("Nexo/task schedule") {
                    AgentTaskWorkScheduler.ensureScheduled(this@NexoApp)
                }
            }
            runStartupStep("Core automation startup unavailable") {
                StartupFirstFrame.optional("Nexo/automation start signal") {
                    io.github.mangi.nexo.fork.tasks.AutomationTriggers.signal(
                        this@NexoApp,
                        io.github.mangi.nexo.fork.tasks.AutomationTrigger.APP_START,
                        java.util.UUID.randomUUID().toString(),
                    )
                }
            }
            runStartupStep("Skill evolution scheduling unavailable") {
                StartupFirstFrame.optional("Nexo/skill evolution schedule") {
                    io.github.mangi.nexo.agent.skill.SkillEvolution.enqueue(this@NexoApp)
                }
            }
            runStartupStep("Official price refresh scheduler unavailable") {
                StartupFirstFrame.optional("Nexo/price refresh schedule") {
                    io.github.mangi.nexo.agent.runtime.AgentOfficialPriceRefresh.schedule(this@NexoApp)
                }
            }
            runStartupStep("Backup scheduler unavailable") {
                StartupFirstFrame.optional("Nexo/backup schedule") {
                    io.github.mangi.nexo.data.repository.AutoBackupScheduler.sync(this@NexoApp)
                }
            }
            applicationScope.launch(Dispatchers.IO) {
                runStartupStep("Personal profile synchronization unavailable") {
                    io.github.mangi.nexo.agent.memory.CoreProfileDocument.observe(this@NexoApp)
                }
            }
            runStartupStep("Knowledge source reconciliation unavailable") {
                io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseRepository.reconcileSources(this@NexoApp)
            }
            runStartupStep("Memory scheduler unavailable") {
                StartupFirstFrame.optional("Nexo/memory schedule") {
                    io.github.mangi.nexo.agent.memory.MemoryMaintenanceScheduler.sync(this@NexoApp)
                }
            }
            runStartupStep("Breeno memory sync scheduler unavailable") {
                StartupFirstFrame.optional("Nexo/breeno memory sync schedule") {
                    io.github.mangi.nexo.agent.memory.ColorOsBreenoMemorySyncScheduler.sync(this@NexoApp)
                }
            }
            runStartupStep("Skill update scheduler unavailable") {
                StartupFirstFrame.optional("Nexo/skill schedule") {
                    io.github.mangi.nexo.agent.capability.SkillUpdateScheduler.sync(this@NexoApp)
                }
            }
            runStartupStep("Proactive digest scheduler unavailable") {
                StartupFirstFrame.optional("Nexo/proactive schedule") {
                    io.github.mangi.nexo.fork.tasks.ProactiveDigestScheduler.sync(this@NexoApp)
                }
            }
            try {
                // Network cleanup must not monopolize the disk/model maintenance lane.
                SpeechOssUpload(this@NexoApp).retryPending {
                    io.github.mangi.nexo.data.repository.SpeechSettingsRepository.credentials(this@NexoApp)
                }
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                AndroidAgentLogger.warn("Nexo speech cleanup unavailable: type=${error.javaClass.simpleName}")
            }
        }
    }

    private suspend fun runStartupStep(
        failureMessage: String,
        errorLevel: Boolean = false,
        block: suspend () -> Unit,
    ) {
        try {
            block()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            val detail = "$failureMessage: type=${failure.safeLogType()}"
            if (errorLevel) AndroidAgentLogger.error(detail) else AndroidAgentLogger.warn(detail)
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        io.github.mangi.nexo.ui.components.CharacterImageCache.trimMemory(level)
        if (!AppProcessPolicy.shouldInitializeFullRuntime(Application.getProcessName(), packageName)) return
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            applicationScope.launch {
                runCatching { LocalSpeechRuntime.releaseKind(io.github.mangi.nexo.agent.voice.LocalSpeechKind.ASR) }
                    .onFailure { AndroidAgentLogger.warn("Nexo local speech unload on UI hidden unavailable: type=${it.safeLogType()}") }
                runCatching {
                    io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager.get(this@NexoApp)
                        .onTrimMemory(level)
                }
            }
            return
        }
        if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            appBrowserSessions.releaseIdlePages()
            io.github.mangi.nexo.ui.components.clearStaticWallpaperBitmapCache()
            io.github.mangi.nexo.ui.components.ComposerImageThumbnails.evictAll()
            io.github.mangi.nexo.ui.markdown.MarkdownImageLoader.evictAll()
            io.github.mangi.nexo.ui.markdown.clearCodeHighlightCache()
            io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling.pressureChanged()
            io.github.mangi.nexo.agent.model.LocalModelResourceOwner.memoryPressure(this, level)
            applicationScope.launch {
                runCatching {
                    io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager.get(this@NexoApp)
                        .onTrimMemory(level)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        io.github.mangi.nexo.ui.components.CharacterImageCache.clear()
        if (!AppProcessPolicy.shouldInitializeFullRuntime(Application.getProcessName(), packageName)) return
        appBrowserSessions.releaseIdlePages()
        io.github.mangi.nexo.ui.components.clearStaticWallpaperBitmapCache()
        io.github.mangi.nexo.ui.components.ComposerImageThumbnails.evictAll()
        io.github.mangi.nexo.ui.markdown.MarkdownImageLoader.evictAll()
        io.github.mangi.nexo.ui.markdown.clearCodeHighlightCache()
        io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling.pressureChanged()
        io.github.mangi.nexo.agent.model.LocalModelResourceOwner.memoryPressure(this, ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        applicationScope.launch {
            runCatching {
                io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager.get(this@NexoApp)
                    .onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            }
        }
    }

    override fun onServiceBind(service: XposedService) {
        synchronized(serviceStateLock) {
            if (serviceInstance !== service) mutableSettingsPreferences.value = null
            serviceInstance = service
        }
        applicationScope.launch {
            prepareServicePreferences(service)
            if (serviceInstance !== service) return@launch
            dispatch(service)
            RuntimeConfigRepository.ensureDefaults(service)
        }
    }

    internal fun prepareSettingsPreferences() {
        val service = serviceInstance ?: return
        if (settingsPreferences.value != null) return
        applicationScope.launch {
            prepareServicePreferences(service)
            if (serviceInstance === service && settingsPreferences.value != null) {
                RuntimeConfigRepository.ensureDefaults(service)
            }
        }
    }

    private suspend fun prepareServicePreferences(service: XposedService) {
        servicePreferencesMutex.withLock {
            if (serviceInstance !== service || settingsPreferences.value != null) return@withLock
            val remotePreferences = HookPreferences.remotePreferencesForUi(service)
            if (serviceInstance !== service) return@withLock
            if (remotePreferences != null && !RuntimeConfigRepository.scrubLegacyHookSnapshot(remotePreferences)) {
                AndroidAgentLogger.warnThrottled("runtime_hook_snapshot_scrub") {
                    "Unable to update the legacy hook configuration snapshot"
                }
            }
            Prefs.reconcileAgentPreferences(remotePreferences)
            if (remotePreferences != null) {
                runCatching { EnhancementSettingsHistory(this@NexoApp).captureConnected(remotePreferences) }
                    .onFailure { error -> AndroidAgentLogger.warn("Enhancement preferences snapshot unavailable: type=${error.safeLogType()}") }
            }
            synchronized(serviceStateLock) {
                if (serviceInstance === service) mutableSettingsPreferences.value = remotePreferences
            }
        }
    }

    override fun onServiceDied(service: XposedService) {
        // 只有当前持有的 service 死亡时才清空并派发 null；
        // 多 framework 场景下死掉的可能是已被替换的旧实例，无需影响 UI。
        HookPreferences.clearRemotePreferencesCache(service)
        val disconnected = synchronized(serviceStateLock) {
            if (serviceInstance !== service) {
                false
            } else {
                serviceInstance = null
                mutableSettingsPreferences.value = null
                true
            }
        }
        if (disconnected) dispatch(null)
    }

    companion object {
        // Service hosts can provide a plain Application. Keep a single process owner in that case.
        private val hostScope by lazy { io.github.mangi.nexo.agent.runtime.AppScope() }

        internal fun scopeFor(context: android.content.Context): io.github.mangi.nexo.agent.runtime.AppScope =
            (context.applicationContext as? NexoApp)?.applicationScope ?: hostScope

        @Volatile
        var serviceInstance: XposedService? = null
            private set
        private val serviceStateLock = Any()
        private val mutableSettingsPreferences = MutableStateFlow<SharedPreferences?>(null)
        internal val settingsPreferences = mutableSettingsPreferences.asStateFlow()

        private val listeners = CopyOnWriteArraySet<ServiceStateListener>()
        private val mainHandler = Handler(Looper.getMainLooper())

        fun addServiceStateListener(listener: ServiceStateListener, notifyImmediately: Boolean) {
            listeners.add(listener)
            if (notifyImmediately) {
                dispatchTo(listener, serviceInstance)
            }
        }

        fun removeServiceStateListener(listener: ServiceStateListener) {
            listeners.remove(listener)
        }

        private fun dispatch(service: XposedService?) {
            listeners.forEach { dispatchTo(it, service) }
        }

        private fun dispatchTo(listener: ServiceStateListener, service: XposedService?) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                listener.onServiceStateChanged(service)
            } else {
                mainHandler.post {
                    if (listeners.contains(listener)) {
                        listener.onServiceStateChanged(service)
                    }
                }
            }
        }

        internal suspend fun runOrderedStartupBarrier(
            awaitPrerequisites: suspend () -> Unit,
            onReady: suspend () -> Unit,
        ) {
            awaitPrerequisites()
            onReady()
        }
    }
}
