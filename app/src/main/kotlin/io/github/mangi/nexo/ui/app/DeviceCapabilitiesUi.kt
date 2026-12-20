package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.device.settingsRuntime
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.libxposed.service.XposedService
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.device.RootAccessState
import io.github.mangi.nexo.agent.device.RootAccessStatus
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityHealth
import io.github.mangi.nexo.agent.accessibility.RootAccessibilityRecovery
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal data class DeviceCapabilitiesUi(
    val root: RootAccessState,
    // 服务回调只反映 Binder 连接，不能用于判断管理器中的模块开关或 Hook 生效状态。
    val xposedConnected: Boolean,
    val tools: AgentToolCapabilities,
) {
    val accessibilityAvailable: Boolean get() = tools.accessibilityAvailable
}


@Composable
internal fun rememberDeviceCapabilities(): DeviceCapabilitiesUi {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val root by RootAccess.state.collectAsStateWithLifecycle()
    val recovery by RootAccessibilityRecovery.state.collectAsStateWithLifecycle()
    var xposedConnected by remember { mutableStateOf(NexoApp.serviceInstance != null) }
    val tools by remember { settingsRuntime.state.map { it.capabilities }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = settingsRuntime.state.value.capabilities)
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(root, xposedConnected, recovery) {
        settingsRuntime.refresh(context, maxAgeMillis = 2_000L)
    }
    LaunchedEffect(context, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            AgentAccessibilityHealth.observeChanges(context).collect {
                settingsRuntime.refresh(context)
            }
        }
    }
    DisposableEffect(owner, context) {
        val listener = object : NexoApp.ServiceStateListener {
            override fun onServiceStateChanged(service: XposedService?) {
                xposedConnected = service != null
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                // Activity-level resume already refreshes Root. Returning between settings
                // entries must not start another su probe and fan out capability recompositions.
                scope.launch { settingsRuntime.refresh(context, maxAgeMillis = 2_000L) }
            }
        }
        NexoApp.addServiceStateListener(listener, notifyImmediately = true)
        owner.lifecycle.addObserver(observer)
        onDispose {
            NexoApp.removeServiceStateListener(listener)
            owner.lifecycle.removeObserver(observer)
        }
    }
    return DeviceCapabilitiesUi(root, xposedConnected, tools.copy(
        rootAvailable = root.isGranted,
        rootState = root,
        lsposedAvailable = xposedConnected,
    ))
}

internal fun RootAccessState.description(context: Context): String = context.getString(
    when {
        isChecking -> R.string.capability_root_checking
        status == RootAccessStatus.GRANTED -> R.string.capability_root_granted
        status == RootAccessStatus.UNAVAILABLE -> R.string.capability_root_unavailable
        status == RootAccessStatus.TIMED_OUT -> R.string.capability_root_timeout
        status == RootAccessStatus.DENIED -> R.string.capability_root_denied
        else -> R.string.capability_root_not_granted
    },
)
