package io.github.mangi.nexo.agent.skill

import io.github.zhh_lgtm.nexo.kernel.api.DiffLineKind
import io.github.zhh_lgtm.nexo.kernel.api.SkillDiffHunk
import io.github.zhh_lgtm.nexo.kernel.api.SkillDiffLine

/**
 * Result of a deterministic line-level Skill diff.
 */
data class SkillDiffResult(
    val hunks: List<SkillDiffHunk>,
    val addedLines: Int,
    val removedLines: Int,
    val unifiedDiff: String,
)

/**
 * Deterministic Myers shortest-edit-script line diff engine for Skill evolution proposals.
 * Rejects identical / no-op bodies by returning `null` from [diff].
 */
object SkillDiffEngine {
    const val DEFAULT_CONTEXT_LINES: Int = 3
    private const val MAX_MYERS_DISTANCE: Int = 1_500

    private data class RawEditOp(
        val kind: DiffLineKind,
        val text: String,
    )

    fun normalizeNewlines(text: String): String =
        text.replace("\r\n", "\n").replace('\r', '\n')

    /**
     * Computes deterministic unified diff hunks and `+N/-M` statistics.
     * Returns `null` when [oldBody] and [proposedBody] are identical after newline normalization.
     */
    fun diff(
        oldBody: String,
        proposedBody: String,
        contextLines: Int = DEFAULT_CONTEXT_LINES,
        oldLabel: String = "a/SKILL.md",
        newLabel: String = "b/SKILL.md",
    ): SkillDiffResult? {
        val hunks = computeHunks(oldBody, proposedBody, contextLines)
        if (hunks.isEmpty()) return null
        var added = 0
        var removed = 0
        for (hunk in hunks) {
            for (line in hunk.lines) {
                when (line.kind) {
                    DiffLineKind.ADDED -> added++
                    DiffLineKind.REMOVED -> removed++
                    DiffLineKind.CONTEXT -> Unit
                }
            }
        }
        if (added == 0 && removed == 0) return null
        return SkillDiffResult(
            hunks = hunks,
            addedLines = added,
            removedLines = removed,
            unifiedDiff = formatUnifiedDiff(hunks, oldLabel = oldLabel, newLabel = newLabel),
        )
    }

    fun computeHunks(
        oldBody: String,
        proposedBody: String,
        contextLines: Int = DEFAULT_CONTEXT_LINES,
    ): List<SkillDiffHunk> {
        val normalizedOld = normalizeNewlines(oldBody)
        val normalizedNew = normalizeNewlines(proposedBody)
        if (normalizedOld == normalizedNew) return emptyList()

        val oldLines = splitLines(normalizedOld)
        val newLines = splitLines(normalizedNew)
        val ops = normalizeEditOrdering(computeEditScript(oldLines, newLines))
        val numbered = assignLineNumbers(ops)
        return groupIntoHunks(numbered, contextLines.coerceAtLeast(0))
    }

    fun formatUnifiedDiff(
        hunks: List<SkillDiffHunk>,
        oldLabel: String = "a/SKILL.md",
        newLabel: String = "b/SKILL.md",
    ): String {
        if (hunks.isEmpty()) return ""
        return buildString {
            append("--- ").append(oldLabel).append('\n')
            append("+++ ").append(newLabel).append('\n')
            for (hunk in hunks) {
                append(hunk.header).append('\n')
                for (line in hunk.lines) {
                    append(line.kind.prefix).append(line.text).append('\n')
                }
            }
        }.trimEnd('\n')
    }

    private fun splitLines(normalized: String): List<String> =
        if (normalized.isEmpty()) emptyList() else normalized.split('\n')

    private fun computeEditScript(oldLines: List<String>, newLines: List<String>): List<RawEditOp> {
        var prefix = 0
        val minLen = minOf(oldLines.size, newLines.size)
        while (prefix < minLen && oldLines[prefix] == newLines[prefix]) {
            prefix++
        }
        var suffix = 0
        while (
            suffix < (minLen - prefix) &&
            oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]
        ) {
            suffix++
        }

        val midOld = oldLines.subList(prefix, oldLines.size - suffix)
        val midNew = newLines.subList(prefix, newLines.size - suffix)
        val middleOps = when {
            midOld.isEmpty() -> midNew.map { RawEditOp(DiffLineKind.ADDED, it) }
            midNew.isEmpty() -> midOld.map { RawEditOp(DiffLineKind.REMOVED, it) }
            else -> myersShortestEditScript(midOld, midNew)
        }

        val result = ArrayList<RawEditOp>(prefix + middleOps.size + suffix)
        for (i in 0 until prefix) {
            result.add(RawEditOp(DiffLineKind.CONTEXT, oldLines[i]))
        }
        result.addAll(middleOps)
        val suffixStart = oldLines.size - suffix
        for (i in suffixStart until oldLines.size) {
            result.add(RawEditOp(DiffLineKind.CONTEXT, oldLines[i]))
        }
        return result
    }

    private fun myersShortestEditScript(a: List<String>, b: List<String>): List<RawEditOp> {
        val n = a.size
        val m = b.size
        val limit = minOf(n + m, MAX_MYERS_DISTANCE)
        val offset = limit
        val v = IntArray(2 * limit + 1)
        val trace = ArrayList<IntArray>()
        var foundD = -1

        for (d in 0..limit) {
            for (k in -d..d step 2) {
                val down = k == -d || (k != d && v[offset + k - 1] < v[offset + k + 1])
                var x = if (down) v[offset + k + 1] else v[offset + k - 1] + 1
                var y = x - k
                while (x < n && y < m && a[x] == b[y]) {
                    x++
                    y++
                }
                v[offset + k] = x
                if (x == n && y == m) {
                    foundD = d
                    break
                }
            }
            val snapshot = IntArray(2 * d + 1)
            for (k in -d..d) {
                snapshot[k + d] = v[offset + k]
            }
            trace.add(snapshot)
            if (foundD >= 0) break
        }

        if (foundD < 0) {
            return buildList(n + m) {
                a.forEach { add(RawEditOp(DiffLineKind.REMOVED, it)) }
                b.forEach { add(RawEditOp(DiffLineKind.ADDED, it)) }
            }
        }

        val reversed = ArrayList<RawEditOp>(n + m)
        var x = n
        var y = m
        for (d in foundD downTo 1) {
            val prevD = d - 1
            val prevV = trace[prevD]
            val k = x - y
            val down = k == -d || (k != d && prevV[k - 1 + prevD] < prevV[k + 1 + prevD])
            val prevK = if (down) k + 1 else k - 1
            val prevX = prevV[prevK + prevD]
            val prevY = prevX - prevK
            while (x > prevX && y > prevY) {
                reversed.add(RawEditOp(DiffLineKind.CONTEXT, a[x - 1]))
                x--
                y--
            }
            if (x == prevX) {
                reversed.add(RawEditOp(DiffLineKind.ADDED, b[prevY]))
            } else {
                reversed.add(RawEditOp(DiffLineKind.REMOVED, a[prevX]))
            }
            x = prevX
            y = prevY
        }
        while (x > 0 && y > 0) {
            reversed.add(RawEditOp(DiffLineKind.CONTEXT, a[x - 1]))
            x--
            y--
        }
        reversed.reverse()
        return reversed
    }

    /** Groups adjacent REMOVED lines ahead of ADDED lines for clean git-style unified hunks. */
    private fun normalizeEditOrdering(ops: List<RawEditOp>): List<RawEditOp> {
        val result = ArrayList<RawEditOp>(ops.size)
        val removed = ArrayList<RawEditOp>()
        val added = ArrayList<RawEditOp>()
        fun flush() {
            if (removed.isNotEmpty()) {
                result.addAll(removed)
                removed.clear()
            }
            if (added.isNotEmpty()) {
                result.addAll(added)
                added.clear()
            }
        }
        for (op in ops) {
            when (op.kind) {
                DiffLineKind.CONTEXT -> {
                    flush()
                    result.add(op)
                }
                DiffLineKind.REMOVED -> removed.add(op)
                DiffLineKind.ADDED -> added.add(op)
            }
        }
        flush()
        return result
    }

    private fun assignLineNumbers(ops: List<RawEditOp>): List<SkillDiffLine> {
        var oldNum = 1
        var newNum = 1
        return ops.map { op ->
            when (op.kind) {
                DiffLineKind.CONTEXT -> SkillDiffLine(
                    kind = DiffLineKind.CONTEXT,
                    oldLineNumber = oldNum++,
                    newLineNumber = newNum++,
                    text = op.text,
                )
                DiffLineKind.REMOVED -> SkillDiffLine(
                    kind = DiffLineKind.REMOVED,
                    oldLineNumber = oldNum++,
                    newLineNumber = null,
                    text = op.text,
                )
                DiffLineKind.ADDED -> SkillDiffLine(
                    kind = DiffLineKind.ADDED,
                    oldLineNumber = null,
                    newLineNumber = newNum++,
                    text = op.text,
                )
            }
        }
    }

    private fun groupIntoHunks(
        lines: List<SkillDiffLine>,
        contextLines: Int,
    ): List<SkillDiffHunk> {
        val changedIndices = lines.indices.filter { lines[it].kind != DiffLineKind.CONTEXT }
        if (changedIndices.isEmpty()) return emptyList()

        val ranges = ArrayList<IntRange>()
        var currentStart = (changedIndices.first() - contextLines).coerceAtLeast(0)
        var currentEnd = (changedIndices.first() + contextLines).coerceAtMost(lines.lastIndex)
        for (idx in changedIndices.drop(1)) {
            val nextStart = (idx - contextLines).coerceAtLeast(0)
            val nextEnd = (idx + contextLines).coerceAtMost(lines.lastIndex)
            if (nextStart <= currentEnd + 1) {
                currentEnd = maxOf(currentEnd, nextEnd)
            } else {
                ranges.add(currentStart..currentEnd)
                currentStart = nextStart
                currentEnd = nextEnd
            }
        }
        ranges.add(currentStart..currentEnd)

        return ranges.map { range ->
            val slice = lines.subList(range.first, range.last + 1).toList()
            val oldCount = slice.count { it.kind != DiffLineKind.ADDED }
            val newCount = slice.count { it.kind != DiffLineKind.REMOVED }
            val oldStart = if (oldCount == 0) {
                lastKnownOldLineBefore(lines, range.first)
            } else {
                slice.first { it.oldLineNumber != null }.oldLineNumber!!
            }
            val newStart = if (newCount == 0) {
                lastKnownNewLineBefore(lines, range.first)
            } else {
                slice.first { it.newLineNumber != null }.newLineNumber!!
            }
            SkillDiffHunk(
                oldStart = oldStart,
                oldCount = oldCount,
                newStart = newStart,
                newCount = newCount,
                lines = slice,
            )
        }
    }

    private fun lastKnownOldLineBefore(lines: List<SkillDiffLine>, index: Int): Int {
        for (i in (index - 1) downTo 0) {
            lines[i].oldLineNumber?.let { return it }
        }
        return 0
    }

    private fun lastKnownNewLineBefore(lines: List<SkillDiffLine>, index: Int): Int {
        for (i in (index - 1) downTo 0) {
            lines[i].newLineNumber?.let { return it }
        }
        return 0
    }
}
