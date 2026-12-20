package io.github.mangi.nexo.agent.accessibility

/** 可在 JVM 中验证的节点身份指纹；viewId 不是列表项唯一标识。 */
data class AccessibilityNodeIdentity(
    val uniqueId: String,
    val windowId: Int,
    val packageName: String,
    val className: String,
    val viewId: String,
    val text: String,
    val description: String,
    val password: Boolean,
) {
    val strong: Boolean
        get() = uniqueId.isNotBlank() || text.isNotBlank() || description.isNotBlank()

    fun matches(refreshed: AccessibilityNodeIdentity): Boolean {
        if (windowId != refreshed.windowId) return false
        if (packageName != refreshed.packageName) return false
        if (className != refreshed.className) return false
        if (password != refreshed.password) return false
        if (uniqueId != refreshed.uniqueId) return false
        if (viewId.isNotBlank() && viewId != refreshed.viewId) return false
        // uniqueId 只证明还是同一个虚拟节点，不证明它仍表达模型观察时的动作语义。
        if (text != refreshed.text) return false
        if (description != refreshed.description) return false
        return true
    }
}

/**
 * 窗口内容变化后，只有真正稳定且在观察范围内可证明唯一的身份才能继续使用。
 * 截断快照无法证明 text/desc 指纹在窗口其余部分不存在重复项。
 */
object AccessibilityIdentityFreshnessPolicy {
    fun canBypassContentChange(
        hasUniqueId: Boolean,
        snapshotTruncated: Boolean,
        identityMatchCount: Int,
    ): Boolean =
        identityMatchCount == 1 && (hasUniqueId || !snapshotTruncated)

    fun canConfirmLiveIdentity(
        hasStrongIdentity: Boolean,
        completeScan: Boolean,
        identityMatchCount: Int,
        sameBounds: Boolean,
        sameActionTargets: Boolean,
    ): Boolean = hasStrongIdentity && completeScan && identityMatchCount == 1 && sameBounds && sameActionTargets
}

internal object AccessibilityClickRelocationPolicy {
    data class Candidate(
        val windowId: Int,
        val packageName: String,
        val className: String,
        val viewId: String,
        val text: String,
        val description: String,
        val password: Boolean,
        val editable: Boolean,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    )

    fun select(original: Candidate, candidates: List<Candidate>): Int? {
        if (original.password || original.editable ||
            (original.text.isBlank() && original.description.isBlank())) return null
        val scored = candidates.mapIndexedNotNull { index, candidate ->
            if (candidate.password || candidate.editable || candidate.windowId != original.windowId ||
                candidate.packageName != original.packageName || candidate.className != original.className ||
                candidate.viewId != original.viewId || candidate.text != original.text ||
                candidate.description != original.description) return@mapIndexedNotNull null
            val positionMatches = candidate.left == original.left && candidate.top == original.top &&
                candidate.right == original.right && candidate.bottom == original.bottom
            // Limit drift to a translation smaller than half a control on each axis.
            val width = original.right.toLong() - original.left
            val height = original.bottom.toLong() - original.top
            val nearby = width > 0 && height > 0 &&
                width == candidate.right.toLong() - candidate.left && height == candidate.bottom.toLong() - candidate.top &&
                kotlin.math.abs(candidate.left.toLong() - original.left) * 2 < width &&
                kotlin.math.abs(candidate.top.toLong() - original.top) * 2 < height
            val score = (if (original.viewId.isNotBlank()) 4 else 0) +
                (if (original.text.isNotBlank()) 3 else 0) +
                (if (original.description.isNotBlank()) 3 else 0) + 2 +
                (if (positionMatches) 1 else 0)
            Triple(index, score, positionMatches || nearby && score >= 9)
        }
        // A position cannot disambiguate repeated semantic items safely.
        val match = scored.singleOrNull() ?: return null
        return match.first.takeIf { match.third && match.second >= 6 }
    }
}

internal object AccessibilitySilentExpandPolicy {
    private val labels = setOf("展开", "展开更多", "显示更多", "expand", "show more")

    fun eligible(
        text: String, description: String, hasExpand: Boolean, hasCollapse: Boolean,
        selfTarget: Boolean, checkable: Boolean, selected: Boolean, editable: Boolean,
        password: Boolean, longClickable: Boolean,
    ): Boolean {
        val label = text.trim().lowercase()
        val desc = description.trim().lowercase()
        return (label in labels || desc in labels) &&
            (label.isEmpty() || label in labels) && (desc.isEmpty() || desc in labels) &&
            hasExpand && !hasCollapse && selfTarget && !checkable && !selected &&
            !editable && !password && !longClickable
    }
}
