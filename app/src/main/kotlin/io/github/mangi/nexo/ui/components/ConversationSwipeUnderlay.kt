package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.ui.model.ConversationFolderUi
import io.github.mangi.nexo.ui.model.ConversationSummaryUi
import kotlin.math.abs
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Computes the revealed swipe ratio [0f..1f] and smooth icon/label fade alpha [0f..1f]
 * so pin/delete underlays never flash abruptly or bleed through translucent foreground cards.
 */
internal data class SwipeUnderlayReveal(
    val widthPx: Float,
    val revealRatio: Float,
    val containerAlpha: Float,
    val contentAlpha: Float,
)

internal fun computeSwipeUnderlayReveal(
    swipeOffsetPx: Float,
    thresholdPx: Float,
): SwipeUnderlayReveal {
    val widthPx = abs(swipeOffsetPx)
    if (widthPx <= 0.5f) {
        return SwipeUnderlayReveal(widthPx = 0f, revealRatio = 0f, containerAlpha = 0f, contentAlpha = 0f)
    }
    val ratio = (widthPx / thresholdPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
    val containerAlpha = (0.38f + 0.62f * ratio).coerceIn(0f, 1f)
    val contentAlpha = ((ratio - 0.20f) / 0.60f).coerceIn(0f, 1f)
    return SwipeUnderlayReveal(
        widthPx = widthPx,
        revealRatio = ratio,
        containerAlpha = containerAlpha,
        contentAlpha = contentAlpha,
    )
}

/**
 * Opaque backing color applied strictly while a sidebar row is actively swiping (`swipeOffset != 0f`)
 * so Liquid Glass / low-opacity foreground cards never let underlay labels bleed through.
 */
@Composable
internal fun conversationSwipeOpaqueBackingColor(): Color {
    val colors = MiuixTheme.colorScheme
    val light = colors.background.luminance() > 0.5f
    return if (light) Color.White else Color(0xFF1C1E23)
}

/**
 * Deferred-read overload that isolates swipe-offset state reads strictly to the underlay scope so
 * horizontal dragging never recomposes the foreground conversation/meeting row.
 */
@Composable
internal fun BoxScope.ConversationSwipeUnderlay(
    swipeOffsetProvider: () -> Float,
    pinThresholdPx: Float,
    deleteThresholdPx: Float,
    shape: Shape,
    pinIcon: ImageVector,
    deleteIcon: ImageVector,
    pinLabel: String,
    deleteLabel: String,
    iconSize: Dp,
    horizontalInset: Dp,
    gap: Dp = 8.dp,
) {
    val offset = swipeOffsetProvider()
    if (abs(offset) <= 0.5f) return
    val isDelete = offset < 0f
    ConversationSwipeUnderlay(
        swipeOffsetPx = offset,
        revealThresholdPx = if (isDelete) deleteThresholdPx else pinThresholdPx,
        shape = shape,
        icon = if (isDelete) deleteIcon else pinIcon,
        label = if (isDelete) deleteLabel else pinLabel,
        iconSize = iconSize,
        horizontalInset = horizontalInset,
        gap = gap,
    )
}

/**
 * Clipped horizontal strip underlay for sidebar pin/delete gestures:
 * - Renders ONLY inside the actually uncovered strip (`abs(swipeOffsetPx)` wide, anchored at left for
 *   right-swipe or right for left-swipe), so it never sits behind the sliding foreground card;
 * - Smoothly fades container and icon/label with reveal ratio;
 * - Skips composition completely when `swipeOffsetPx` is at rest.
 */
@Composable
internal fun BoxScope.ConversationSwipeUnderlay(
    swipeOffsetPx: Float,
    revealThresholdPx: Float,
    shape: Shape,
    icon: ImageVector,
    label: String,
    iconSize: Dp,
    horizontalInset: Dp,
    gap: Dp = 8.dp,
) {
    val reveal = computeSwipeUnderlayReveal(swipeOffsetPx, revealThresholdPx)
    if (reveal.widthPx <= 0.5f) return

    val isDelete = swipeOffsetPx < 0f
    val colors = MiuixTheme.colorScheme
    val containerColor = if (isDelete) colors.errorContainer else colors.tertiaryContainer
    val contentColor = if (isDelete) colors.onErrorContainer else colors.onTertiaryContainer
    val stripWidthDp = with(LocalDensity.current) { reveal.widthPx.toDp() }

    Box(
        modifier = Modifier
            .align(if (isDelete) Alignment.CenterEnd else Alignment.CenterStart)
            .fillMaxHeight()
            .width(stripWidthDp)
            .clip(shape)
            .clipToBounds()
            .background(containerColor.copy(alpha = reveal.containerAlpha)),
        contentAlignment = if (isDelete) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        if (reveal.contentAlpha > 0.01f) {
            Row(
                modifier = Modifier
                    .padding(horizontal = horizontalInset)
                    .graphicsLayer {
                        alpha = reveal.contentAlpha
                        val s = 0.88f + 0.12f * reveal.contentAlpha
                        scaleX = s
                        scaleY = s
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(iconSize),
                    tint = contentColor,
                )
                NexoSingleLineText(
                    text = label,
                    style = MiuixTheme.textStyles.footnote1,
                    color = contentColor,
                )
            }
        }
    }
}

internal val LocalConversationPaneNowMillis = compositionLocalOf { System.currentTimeMillis() }

internal sealed interface PreparedChatDrawerBlock {
    data class FolderHeading(
        val key: String,
        val group: ConversationDrawerGroup,
        val depth: Int,
    ) : PreparedChatDrawerBlock

    data class SectionHeading(
        val key: String,
        val sectionKey: String,
        val group: ConversationDrawerGroup,
        val isFirstSection: Boolean,
        val expanded: Boolean,
    ) : PreparedChatDrawerBlock

    data class ChatRows(
        val items: List<ConversationSummaryUi>,
        val groupIds: Set<String>,
        val branchParents: Set<String>,
        val startPaddingDp: Int,
    ) : PreparedChatDrawerBlock
}

internal data class PreparedMeetingGroupBlock(
    val group: MeetingPaneGroup,
    val sectionKey: String,
    val expanded: Boolean,
)

internal fun prepareChatDrawerBlocks(
    groups: List<ConversationDrawerGroup>,
    collapsedFolderIds: Set<String>,
    collapsedSectionKeys: Set<String>,
    query: String,
): List<PreparedChatDrawerBlock> {
    val searching = query.isNotBlank()
    return buildList {
        groups.forEachIndexed { groupIndex, group ->
            val folder = (group.section as? ConversationDrawerSection.Folder)?.folder
            if (folder != null) {
                val folderRows = ConversationFolderVisibilityPolicy.flattenVisibleFolders(
                    root = group,
                    collapsedFolderIds = collapsedFolderIds,
                    forceExpanded = searching,
                )
                folderRows.forEach { folderRow ->
                    val folderGroup = folderRow.group
                    val currentFolder = (folderGroup.section as ConversationDrawerSection.Folder).folder
                    if (folderRow.heading) {
                        add(
                            PreparedChatDrawerBlock.FolderHeading(
                                key = "folder-${currentFolder.id}",
                                group = folderGroup,
                                depth = folderRow.depth,
                            ),
                        )
                    } else if (folderGroup.items.isNotEmpty()) {
                        add(
                            PreparedChatDrawerBlock.ChatRows(
                                items = folderGroup.items,
                                groupIds = folderGroup.items.mapTo(hashSetOf(), ConversationSummaryUi::id),
                                branchParents = folderGroup.items.mapNotNullTo(hashSetOf()) { it.branchParentConversationId },
                                startPaddingDp = (folderRow.depth + 1) * 12,
                            ),
                        )
                    }
                }
            } else {
                val sectionKey = group.section.stableKey
                val expanded = searching || sectionKey !in collapsedSectionKeys
                add(
                    PreparedChatDrawerBlock.SectionHeading(
                        key = "section-$sectionKey",
                        sectionKey = sectionKey,
                        group = group,
                        isFirstSection = groupIndex == 0,
                        expanded = expanded,
                    ),
                )
                if (expanded && group.items.isNotEmpty()) {
                    add(
                        PreparedChatDrawerBlock.ChatRows(
                            items = group.items,
                            groupIds = group.items.mapTo(hashSetOf(), ConversationSummaryUi::id),
                            branchParents = group.items.mapNotNullTo(hashSetOf()) { it.branchParentConversationId },
                            startPaddingDp = 0,
                        ),
                    )
                }
            }
        }
    }
}

internal fun prepareMeetingGroupBlocks(
    meetingGroups: List<MeetingPaneGroup>,
    meetingFolders: List<ConversationFolderUi>,
    collapsedFolderIds: Set<String>,
    collapsedSectionKeys: Set<String>,
    meetingQuery: String,
): List<PreparedMeetingGroupBlock> {
    val searching = meetingQuery.isNotBlank()
    return buildList {
        meetingGroups.forEach { group ->
            val folder = group.folder
            val hiddenByParent = folder != null && !searching &&
                ConversationFolderVisibilityPolicy.hasCollapsedAncestor(folder, meetingFolders, collapsedFolderIds)
            if (!hiddenByParent) {
                val sectionKey = group.scope
                val expanded = searching || if (folder != null) {
                    folder.id !in collapsedFolderIds
                } else {
                    sectionKey !in collapsedSectionKeys
                }
                add(PreparedMeetingGroupBlock(group = group, sectionKey = sectionKey, expanded = expanded))
            }
        }
    }
}

/**
 * 带水平方向锁的侧栏行滑动手势：纵向偏移先过 touchSlop 时立即让出给 LazyColumn，
 * 仅在明确水平主导滑动（dx > dy * 1.35）时接管置顶/删除位移，确保侧栏竖向滚动零卡顿。
 */
internal suspend fun PointerInputScope.detectHorizontalRowSwipe(
    maxDeletePx: Float,
    maxPinPx: Float,
    onStartSwipe: () -> Unit,
    onOffsetChange: (Float) -> Unit,
    onCommit: (Float) -> Unit,
    onFinished: () -> Unit,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val slop = viewConfiguration.touchSlop
        var totalX = 0f
        var totalY = 0f
        var draggedPx = 0f
        var lockedHorizontal = false
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
            if (!change.pressed) return@awaitEachGesture
            val delta = change.positionChange()
            totalX += delta.x
            totalY += delta.y
            val absX = abs(totalX)
            val absY = abs(totalY)
            if (absY > slop && absY >= absX * 0.75f) {
                return@awaitEachGesture
            }
            if (absX > slop && absX > absY * 1.35f) {
                lockedHorizontal = true
                draggedPx = totalX.coerceIn(-maxDeletePx, maxPinPx)
                change.consume()
                break
            }
        }
        if (!lockedHorizontal) return@awaitEachGesture
        onStartSwipe()
        onOffsetChange(draggedPx)
        try {
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                if (change.isConsumed || event.changes.any { it.id != down.id && it.pressed }) return@awaitEachGesture
                val released = change.changedToUp()
                val deltaX = change.positionChange().x
                if (deltaX != 0f) {
                    draggedPx = (draggedPx + deltaX).coerceIn(-maxDeletePx, maxPinPx)
                    onOffsetChange(draggedPx)
                    change.consume()
                }
                if (released) {
                    onCommit(draggedPx)
                    break
                }
                if (!change.pressed) break
            }
        } finally {
            onFinished()
        }
    }
}
