package io.github.mangi.nexo.ui.screens.characters

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.roleplay.CharacterProfile
import io.github.mangi.nexo.agent.roleplay.CharacterWorldbookSupport
import io.github.mangi.nexo.ui.components.CharacterAvatar
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 角色库 2 列紧凑卡片比例（1.15f，约 160dp 高，手机端单屏可见近 3 行），裁剪时对齐顶部保留人物上半身。 */
internal const val CharacterPortraitAspect = 1.15f
internal val CharacterPortraitCorner = 16.dp

/**
 * 角色库卡片：整张图铺满，底部渐暗承载紧凑名字与单行标签/简介。
 * 收藏星标悬浮在右上角，点击不进入详情。
 */
@Composable
internal fun CharacterPortraitCard(
    profile: CharacterProfile,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val card = profile.card
    BoxWithConstraints(
        modifier = modifier
            .aspectRatio(CharacterPortraitAspect)
            .squircleClip(CharacterPortraitCorner)
            .background(MiuixTheme.colorScheme.surfaceContainerHigh)
            .squircleBorder(0.5.dp, Color.White.copy(alpha = 0.10f), CharacterPortraitCorner)
            .clickable(onClick = onClick),
    ) {
        CharacterAvatar(
            name = card.name,
            avatarPath = profile.avatarPath,
            size = maxWidth.coerceAtLeast(maxHeight),
            shape = RectangleShape,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.34f to Color.Transparent,
                        0.72f to Color.Black.copy(alpha = 0.46f),
                        1f to Color.Black.copy(alpha = 0.82f),
                    ),
                ),
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(4.dp)
                .size(32.dp)
                .clip(CircleShape)
                .clickable(onClick = onToggleFavorite),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .background(Color.Black.copy(alpha = 0.30f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (card.favorite) NexoIcons.Star else NexoIcons.StarOutline,
                    contentDescription = if (card.favorite) "取消收藏" else "收藏",
                    modifier = Modifier.size(15.dp),
                    tint = if (card.favorite) FavoriteColor else Color.White,
                )
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = card.name,
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val visibleTags = card.tags.map(String::trim).filter(String::isNotBlank)
            val bookCount = CharacterWorldbookSupport.rawEntries(card.characterBook).size
            val pills = buildList {
                visibleTags.take(2).forEach { add(it) }
                if (size < 2 && bookCount > 0) add("世界书 $bookCount")
            }
            if (pills.isNotEmpty()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    pills.forEach { tag -> PortraitTag(tag) }
                }
            } else {
                val subtitle = card.rawNickname.trim()
                    .ifBlank { card.description.lineSequence().map(String::trim).firstOrNull(String::isNotBlank).orEmpty() }
                    .ifBlank { card.personality.lineSequence().map(String::trim).firstOrNull(String::isNotBlank).orEmpty() }
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MiuixTheme.textStyles.footnote2,
                        color = Color.White.copy(alpha = 0.78f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun PortraitTag(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote2,
        color = Color.White.copy(alpha = 0.92f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.18f))
            .padding(horizontal = 6.dp, vertical = 1.5.dp),
    )
}

/** 收藏星标的暖金色，固定值保证落在任意头像上都可辨认。 */
internal val FavoriteColor = Color(0xFFFFC94D)

/**
 * 网格末尾的新建卡：与紧凑角色卡同比例（1.15f）同圆角（16dp）的描边占位，
 * 上半区新建、下方导入两个入口，视觉上弱于真实角色，不抢主内容。
 */
@Composable
internal fun CharacterAddTile(
    enabled: Boolean,
    onCreate: () -> Unit,
    onImport: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = modifier
            .aspectRatio(CharacterPortraitAspect)
            .squircleClip(CharacterPortraitCorner)
            .background(colors.surfaceContainer)
            .squircleBorder(0.5.dp, colors.outline.copy(alpha = 0.5f), CharacterPortraitCorner),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onCreate),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .background(colors.primary.copy(alpha = 0.10f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(NexoIcons.Add, contentDescription = null, modifier = Modifier.size(20.dp), tint = colors.primary)
            }
            Spacer(Modifier.height(6.dp))
            Text("新建角色", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium, color = colors.onSurface)
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.5.dp)
                .background(colors.outline.copy(alpha = 0.4f)),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onImport)
                .padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(NexoIcons.FileUpload, contentDescription = null, modifier = Modifier.size(15.dp), tint = colors.onSurfaceVariantSummary)
            Spacer(Modifier.width(5.dp))
            Text("导入角色卡", style = MiuixTheme.textStyles.footnote1, color = colors.onSurfaceVariantSummary)
        }
    }
}
