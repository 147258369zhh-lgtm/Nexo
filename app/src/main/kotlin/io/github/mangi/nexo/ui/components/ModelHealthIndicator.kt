package io.github.mangi.nexo.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.mangi.nexo.data.repository.ModelHealthRecord
import io.github.mangi.nexo.application.model.healthIsStale
import io.github.zhh_lgtm.nexo.ui.providers.ModelConnectivityDot
import io.github.zhh_lgtm.nexo.ui.providers.ModelConnectivityStatus

/** Shows yellow-green when reachable, red when failed, pulsing amber while probing, or neutral when unchecked. */
@Composable
internal fun ModelHealthIndicator(
    modelId: String,
    health: ModelHealthRecord?,
    modifier: Modifier = Modifier,
    probing: Boolean = false,
    showUnchecked: Boolean = false,
) {
    val current = health?.takeIf { it.wireModelId == modelId && !healthIsStale(it.checkedAt) }
    val status = when {
        probing -> ModelConnectivityStatus.PROBING
        current?.verified == true -> ModelConnectivityStatus.VERIFIED
        current?.verified == false -> ModelConnectivityStatus.FAILED
        showUnchecked -> ModelConnectivityStatus.UNCHECKED
        else -> return
    }
    val description = when (status) {
        ModelConnectivityStatus.PROBING -> "正在检测模型连通性"
        ModelConnectivityStatus.VERIFIED -> "模型检测畅通"
        ModelConnectivityStatus.FAILED -> "模型检测不通：${current?.message.orEmpty()}"
        ModelConnectivityStatus.UNCHECKED -> "尚未检测"
    }
    ModelConnectivityDot(
        status = status,
        contentDescription = description,
        modifier = modifier,
    )
}
