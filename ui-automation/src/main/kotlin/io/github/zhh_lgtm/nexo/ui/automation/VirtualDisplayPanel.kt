package io.github.zhh_lgtm.nexo.ui.automation

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import android.view.MotionEvent
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text

internal val VirtualDisplayControlSurface = Color(0xFF14161B)
internal val VirtualDisplayControlText = Color.White
private val VirtualDisplayEarNormal = Color(0xF01C2029)
private val VirtualDisplayEarWarning = Color(0xF5C62828)
private val VirtualDisplayPanelBorder = Color.White.copy(alpha = 0.18f)
private val VirtualDisplayDivider = Color.White.copy(alpha = 0.10f)

/**
 * Frameless virtual display surface with an external protruding ear-tab handle in mini mode
 * and a clean bottom-only control bar in fullscreen takeover mode.
 */
@Composable
fun VirtualDisplayPanel(
    expanded: Boolean,
    warning: Boolean,
    warningDescription: String,
    pauseLabel: String,
    stopLabel: String,
    takeoverLabel: String,
    returnLabel: String,
    controlsLabel: String,
    canPause: Boolean,
    canTakeOver: Boolean,
    onPause: () -> Unit,
    onStop: () -> Unit,
    onTakeOver: () -> Unit,
    onReturn: () -> Unit,
    onDragBy: (Float, Float) -> Unit,
    onDragEnd: () -> Unit,
    modifier: Modifier = Modifier,
    additionalControls: @Composable ColumnScope.() -> Unit = {},
    collapseLabel: String = "",
    moveLabel: String = "",
    onCollapse: (() -> Unit)? = null,
    onMove: (() -> Unit)? = null,
    canMove: Boolean = true,
    draggable: Boolean = true,
    picture: @Composable () -> Unit,
) {
    var controlsVisible by remember(expanded) { mutableStateOf(false) }
    var handleOnLeft by remember { mutableStateOf(false) }
    val screenWidth = with(LocalDensity.current) { LocalConfiguration.current.screenWidthDp.dp.toPx() }
    var dragging by remember(expanded) { mutableStateOf(false) }
    var targetLeft by remember { mutableStateOf(false) }
    val dragModifier = if (!expanded && draggable) pictureDrag(
        onDragBy = { dx, dy -> dragging = true; onDragBy(dx, dy) },
        onDragEnd = { dragging = false; handleOnLeft = targetLeft; onDragEnd() },
    ) else Modifier

    Column(
        modifier.onGloballyPositioned { coordinates ->
            targetLeft = coordinates.positionOnScreen().x + coordinates.size.width / 2f > screenWidth / 2f
            if (!dragging) handleOnLeft = targetLeft
        },
    ) {
        if (expanded) {
            // Fullscreen takeover mode: 100% frameless top/left/right, controls strictly on bottom bar.
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Box(Modifier.fillMaxSize()) { picture() }
                if (warning) {
                    Box(
                        Modifier.align(Alignment.TopEnd)
                            .padding(10.dp)
                            .size(10.dp)
                            .background(Color(0xFFE53935), CircleShape)
                            .semantics { contentDescription = warningDescription },
                    )
                }
            }
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(VirtualDisplayPanelBorder))
            Row(
                Modifier.fillMaxWidth()
                    .background(VirtualDisplayControlSurface)
                    .navigationBarsPadding()
                    .height(52.dp)
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PanelAction(returnLabel, true, onReturn, Modifier.weight(1f))
                if (onCollapse != null) PanelAction(collapseLabel, true, onCollapse, Modifier.weight(1f))
                if (onMove != null) PanelAction(moveLabel, canMove, onMove, Modifier.weight(1f))
                PanelAction(stopLabel, true, onStop, Modifier.weight(1f))
            }
        } else {
            // Mini floating mode: frameless live picture + clearly visible protruding ear-tab beside the screen.
            Row(
                Modifier.weight(1f).fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (handleOnLeft) {
                    EarTabHandle(
                        onLeft = true,
                        controlsVisible = controlsVisible,
                        warning = warning,
                        warningDescription = warningDescription,
                        controlsLabel = controlsLabel,
                        onToggle = { controlsVisible = !controlsVisible },
                    )
                }
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    Box(
                        Modifier.fillMaxSize()
                            .then(dragModifier),
                    ) {
                        picture()
                    }
                    if (controlsVisible) {
                        Column(
                            Modifier.align(if (handleOnLeft) Alignment.CenterStart else Alignment.CenterEnd)
                                .padding(horizontal = 4.dp, vertical = 6.dp)
                                .width(116.dp)
                                .shadow(8.dp, RoundedCornerShape(12.dp))
                                .clip(RoundedCornerShape(12.dp))
                                .background(VirtualDisplayControlSurface.copy(alpha = 0.95f))
                                .border(0.75.dp, VirtualDisplayPanelBorder, RoundedCornerShape(12.dp))
                                .verticalScroll(rememberScrollState())
                                .padding(vertical = 4.dp),
                        ) {
                            if (onCollapse != null) {
                                PanelAction(collapseLabel, true, onCollapse, Modifier.fillMaxWidth())
                                PanelDivider()
                            }
                            PanelAction(takeoverLabel, canTakeOver, {
                                controlsVisible = false
                                onTakeOver()
                            }, Modifier.fillMaxWidth())
                            PanelDivider()
                            PanelAction(pauseLabel, canPause, onPause, Modifier.fillMaxWidth())
                            PanelDivider()
                            if (onMove != null) {
                                PanelAction(moveLabel, canMove, onMove, Modifier.fillMaxWidth())
                                PanelDivider()
                            }
                            PanelAction(stopLabel, true, {
                                controlsVisible = false
                                onStop()
                            }, Modifier.fillMaxWidth())
                            additionalControls()
                        }
                    }
                }
                if (!handleOnLeft) {
                    EarTabHandle(
                        onLeft = false,
                        controlsVisible = controlsVisible,
                        warning = warning,
                        warningDescription = warningDescription,
                        controlsLabel = controlsLabel,
                        onToggle = { controlsVisible = !controlsVisible },
                    )
                }
            }
        }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun pictureDrag(onDragBy: (Float, Float) -> Unit, onDragEnd: () -> Unit): Modifier {
    val drag by rememberUpdatedState(onDragBy)
    val end by rememberUpdatedState(onDragEnd)
    // WindowManager moves this window during each drag. Local coordinates would count that move twice.
    val slop = androidx.compose.ui.platform.LocalViewConfiguration.current.touchSlop
    return remember(slop) {
        var lastX = 0f
        var lastY = 0f
        var moving = false
        Modifier.pointerInteropFilter { event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.rawX
                    lastY = event.rawY
                    moving = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - lastX
                    val dy = event.rawY - lastY
                    if (moving || dx * dx + dy * dy > slop * slop) {
                        moving = true
                        drag(dx, dy)
                        lastX = event.rawX
                        lastY = event.rawY
                    }
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> if (moving) end()
            }
            true
        }
    }
}

@Composable
private fun EarTabHandle(
    onLeft: Boolean,
    controlsVisible: Boolean,
    warning: Boolean,
    warningDescription: String,
    controlsLabel: String,
    onToggle: () -> Unit,
) {
    val tabShape = if (onLeft) {
        RoundedCornerShape(topStart = 12.dp, bottomStart = 12.dp, topEnd = 4.dp, bottomEnd = 4.dp)
    } else {
        RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp, topEnd = 12.dp, bottomEnd = 12.dp)
    }
    Box(
        Modifier.width(34.dp)
            .height(64.dp)
            .clickable(role = Role.Button, onClick = onToggle)
            .semantics { contentDescription = controlsLabel },
        contentAlignment = if (onLeft) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Column(
            Modifier.width(28.dp)
                .height(52.dp)
                .shadow(4.dp, tabShape)
                .clip(tabShape)
                .background(if (warning) VirtualDisplayEarWarning else VirtualDisplayEarNormal)
                .border(1.dp, Color.White.copy(alpha = if (warning) 0.72f else 0.34f), tabShape),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (warning) {
                Box(
                    Modifier.padding(bottom = 2.dp)
                        .size(7.dp)
                        .background(Color(0xFFFFD54F), CircleShape)
                        .semantics { contentDescription = warningDescription },
                )
            }
            Text(
                text = if (controlsVisible xor onLeft) "‹" else "›",
                color = VirtualDisplayControlText,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun PanelDivider() {
    Box(
        Modifier.fillMaxWidth()
            .padding(horizontal = 10.dp)
            .height(0.5.dp)
            .background(VirtualDisplayDivider),
    )
}

@Composable
fun PanelAction(label: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier.heightIn(min = 44.dp)
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .clip(shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = VirtualDisplayControlText.copy(alpha = if (enabled) 1f else 0.45f),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
