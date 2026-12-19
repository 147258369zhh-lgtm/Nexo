package io.github.mangi.nexo.agent.device

import android.content.Context
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import io.github.mangi.nexo.agent.device.privileged.PrivilegedDeviceBridge
import io.github.mangi.nexo.agent.ime.NexoVirtualImeHelper
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.core.AgentLogger

internal fun RootShellDeviceController(
    logger: AgentLogger,
    screenshotExcludedPackages: () -> Set<String> = { emptySet() },
    rootAvailable: () -> Boolean = { RootAccess.isGranted },
    guiLease: VirtualDisplayLease? = null,
    context: Context? = null,
    privilegedClient: NexoPrivilegedServerClient? = null,
    shellTransportOverride: DeviceRootShellTransport? = null,
): RootShellDeviceController = RootShellDeviceController(
    logger = logger,
    screenshotExcludedPackages = screenshotExcludedPackages,
    rootAvailable = rootAvailable,
    guiLease = guiLease,
    context = context,
    accessibilityClient = { AgentAccessibilityBridge.client(context) },
    privilegedBridge = PrivilegedDeviceBridge(context, rootAvailable, privilegedClient),
    shellTransport = shellTransportOverride ?: DeviceRootShellTransport(logger, rootAvailable, context),
)

internal fun DeviceRootShellTransport(
    logger: AgentLogger,
    rootAvailable: () -> Boolean,
    context: Context?,
    suTextRunnerOverride: ((command: String, timeoutSeconds: Long) -> ShellTextResult)? = null,
    uiNodesDumperOverride: ((maxNodes: Int, displayId: Int) -> List<RootShellDeviceController.UiNode>)? = null,
    rootImeOverride: ((text: String, replaceExisting: Boolean) -> ShellTextResult)? = null,
): DeviceRootShellTransport = DeviceRootShellTransport(
    logger = logger,
    rootAvailable = rootAvailable,
    context = context,
    suTextRunnerOverride = suTextRunnerOverride,
    uiNodesDumperOverride = uiNodesDumperOverride,
    rootImeOverride = rootImeOverride,
    ime = DeviceImeInput(NexoVirtualImeHelper::tryInjectText),
)
