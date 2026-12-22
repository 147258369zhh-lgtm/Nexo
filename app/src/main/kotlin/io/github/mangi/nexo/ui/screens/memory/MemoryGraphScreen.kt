package io.github.mangi.nexo.ui.screens.memory

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import kotlinx.coroutines.CancellationException

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.application.memory.MemoryGraphReads
import io.github.mangi.nexo.application.memory.MemorySkillSuggestion
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryGraphEdge
import io.github.zhh_lgtm.nexo.memory.MemoryGraphNode
import io.github.zhh_lgtm.nexo.memory.MemoryGraphNodeKind
import io.github.zhh_lgtm.nexo.memory.MemoryGraphSnapshot
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import io.github.zhh_lgtm.nexo.ui.foundation.NexoFrameEffect
import io.github.zhh_lgtm.nexo.ui.foundation.NexoPageLoadingIndicator
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt

private data class LabelBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun intersects(other: LabelBox, pad: Float = 4f): Boolean =
        left - pad < other.right && right + pad > other.left &&
            top - pad < other.bottom && bottom + pad > other.top
}

private data class MeasuredGraphText(
    val nodeNormal: Map<String, TextLayoutResult>,
    val nodeSelected: Map<String, TextLayoutResult>,
    val edgeRelations: Map<String, TextLayoutResult>,
)

/**
 * Dedicated camera & live elastic physics state read strictly inside Canvas draw + gesture loop.
 * Never triggers composable recomposition during 120fps pan, pinch-zoom, or node dragging.
 */
@Stable
private class ObsidianGraphSimulation {
    var zoom by mutableFloatStateOf(1.0f)
    var panX by mutableFloatStateOf(0f)
    var panY by mutableFloatStateOf(0f)
    var physicsTick by mutableIntStateOf(0)

    var flingVx = 0f
    var flingVy = 0f
    var hasTarget = false
    var targetZoom = 1.0f
    var targetPanX = 0f
    var targetPanY = 0f

    var nodeIds: List<String> = emptyList()
    var indexById: Map<String, Int> = emptyMap()
    var px = FloatArray(0)
    var py = FloatArray(0)
    var baseX = FloatArray(0)
    var baseY = FloatArray(0)
    var vx = FloatArray(0)
    var vy = FloatArray(0)
    var edgeU = IntArray(0)
    var edgeV = IntArray(0)
    var edgeWeight = FloatArray(0)
    var draggedIndex = -1

    var active by mutableStateOf(false)

    fun syncGraph(nodes: List<MemoryGraphNode>, edges: List<MemoryGraphEdge>, basePositions: Map<String, Pair<Float, Float>>) {
        val oldIndex = indexById
        val oldPx = px
        val oldPy = py
        val n = nodes.size
        val nextIds = ArrayList<String>(n)
        val nextMap = HashMap<String, Int>(n * 2)
        val nx = FloatArray(n)
        val ny = FloatArray(n)
        val nbx = FloatArray(n)
        val nby = FloatArray(n)
        for (i in 0 until n) {
            val id = nodes[i].id
            nextIds.add(id)
            nextMap[id] = i
            val base = basePositions[id] ?: (0f to 0f)
            nbx[i] = base.first
            nby[i] = base.second
            val prev = oldIndex[id]
            if (prev != null && prev < oldPx.size) {
                nx[i] = oldPx[prev]
                ny[i] = oldPy[prev]
            } else {
                nx[i] = base.first
                ny[i] = base.second
            }
        }
        val validEdges = ArrayList<Triple<Int, Int, Float>>(edges.size)
        for (e in edges) {
            val u = nextMap[e.sourceId] ?: continue
            val v = nextMap[e.targetId] ?: continue
            if (u != v) validEdges.add(Triple(u, v, e.weight.toFloat().coerceIn(0.4f, 1.8f)))
        }
        nodeIds = nextIds
        indexById = nextMap
        px = nx
        py = ny
        baseX = nbx
        baseY = nby
        vx = FloatArray(n)
        vy = FloatArray(n)
        edgeU = IntArray(validEdges.size) { validEdges[it].first }
        edgeV = IntArray(validEdges.size) { validEdges[it].second }
        edgeWeight = FloatArray(validEdges.size) { validEdges[it].third }
        draggedIndex = -1
        physicsTick++
    }

    fun resetPositions() {
        for (i in px.indices) {
            px[i] = baseX[i]
            py[i] = baseY[i]
            vx[i] = 0f
            vy[i] = 0f
        }
        physicsTick++
    }

    fun stopMotion() {
        flingVx = 0f
        flingVy = 0f
        hasTarget = false
    }

    fun glideTo(zoomTo: Float, panXTo: Float, panYTo: Float) {
        flingVx = 0f
        flingVy = 0f
        targetZoom = zoomTo.coerceIn(0.28f, 4.2f)
        targetPanX = panXTo
        targetPanY = panYTo
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
            zoom = targetZoom
            panX = targetPanX
            panY = targetPanY
            hasTarget = false
            active = false
            return
        }
        hasTarget = true
        active = true
    }

    fun wakePhysics() {
        active = true
    }

    fun step(dtSec: Float, elasticEnabled: Boolean): Boolean {
        var keepRunning = false

        // 1. Inertial fling pan
        if (abs(flingVx) > 8f || abs(flingVy) > 8f) {
            panX += flingVx * dtSec
            panY += flingVy * dtSec
            val decay = exp(-5.8f * dtSec)
            flingVx *= decay
            flingVy *= decay
            keepRunning = true
        } else {
            flingVx = 0f
            flingVy = 0f
        }

        // 2. Smooth animated camera glide (tap focus / reset fit)
        if (hasTarget) {
            val factor = 1f - exp(-11f * dtSec)
            zoom += (targetZoom - zoom) * factor
            panX += (targetPanX - panX) * factor
            panY += (targetPanY - panY) * factor
            if (abs(targetZoom - zoom) < 0.002f && abs(targetPanX - panX) < 0.5f && abs(targetPanY - panY) < 0.5f) {
                zoom = targetZoom
                panX = targetPanX
                panY = targetPanY
                hasTarget = false
            } else {
                keepRunning = true
            }
        }

        // 3. Real-time Obsidian damped elastic neighbor simulation + pairwise node separation
        val n = px.size
        if (elasticEnabled && n > 1) {
            var maxSpeedSq = 0f
            for (i in 0 until n) {
                if (i == draggedIndex) {
                    vx[i] = 0f
                    vy[i] = 0f
                    continue
                }
                val ax = (baseX[i] - px[i]) * 2.1f
                val ay = (baseY[i] - py[i]) * 2.1f
                vx[i] += ax * dtSec
                vy[i] += ay * dtSec
            }
            for (e in edgeU.indices) {
                val u = edgeU[e]
                val v = edgeV[e]
                val dx = px[v] - px[u]
                val dy = py[v] - py[u]
                val bx = baseX[v] - baseX[u]
                val by = baseY[v] - baseY[u]
                val targetDist = sqrt(bx * bx + by * by).coerceAtLeast(0.24f)
                val dist = sqrt(dx * dx + dy * dy).coerceAtLeast(1e-4f)
                val stretch = (dist - targetDist) * 4.8f * edgeWeight[e]
                val fx = (dx / dist) * stretch * dtSec
                val fy = (dy / dist) * stretch * dtSec
                if (u != draggedIndex) {
                    vx[u] += fx; vy[u] += fy
                }
                if (v != draggedIndex) {
                    vx[v] -= fx; vy[v] -= fy
                }
            }
            // Lightweight short-range pairwise node-node repulsion so dragged/elastic nodes never collapse together
            val minSep = 0.22f
            val minSepSq = minSep * minSep
            for (i in 0 until n) {
                for (j in i + 1 until n) {
                    var rx = px[i] - px[j]
                    var ry = py[i] - py[j]
                    var dSq = rx * rx + ry * ry
                    if (dSq >= minSepSq) continue
                    if (dSq < 1e-5f) {
                        rx = 0.01f * ((i % 3) - 1 + 0.5f)
                        ry = 0.01f * ((j % 3) - 1 + 0.5f)
                        dSq = rx * rx + ry * ry
                    }
                    val d = sqrt(dSq)
                    val push = ((minSep - d) / minSep) * 3.4f * dtSec
                    val fx = (rx / d) * push
                    val fy = (ry / d) * push
                    if (i != draggedIndex) {
                        vx[i] += fx; vy[i] += fy
                    }
                    if (j != draggedIndex) {
                        vx[j] -= fx; vy[j] -= fy
                    }
                }
            }
            val damping = exp(-8.5f * dtSec)
            for (i in 0 until n) {
                if (i == draggedIndex) continue
                vx[i] *= damping
                vy[i] *= damping
                px[i] += vx[i] * dtSec
                py[i] += vy[i] * dtSec
                val s = vx[i] * vx[i] + vy[i] * vy[i]
                if (s > maxSpeedSq) maxSpeedSq = s
            }
            if (draggedIndex >= 0 || maxSpeedSq > 0.00012f) {
                physicsTick++
                keepRunning = true
            }
        }
        return keepRunning
    }
}

/**
 * Obsidian-grade 120fps interactive relationship graph for Nexo Memory 2.0.
 * Uses a zero-recomposition viewport + damped spring physics + cached text layout + label de-collision.
 */
@Composable
internal fun MemoryGraphScreen(
    names: Map<String, String>,
    onBack: () -> Unit,
    onOpenEntry: (String) -> Unit,
    onOpenKnowledgeDocument: (String) -> Unit,
    mode: GraphMode,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val scheme = MiuixTheme.colorScheme
    val isDark = scheme.background.luminance() < 0.5f
    val glass = LocalNexoDesignTokens.current.skin.isGlass
    val textMeasurer = rememberTextMeasurer()

    var snapshot by remember { mutableStateOf<MemoryGraphSnapshot?>(null) }
    var skillSuggestions by remember { mutableStateOf<List<MemorySkillSuggestion>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var rebuilding by remember { mutableStateOf(false) }

    var filter by rememberSaveable(mode) { mutableStateOf(GraphFilter.ALL) }
    val documents = mode == GraphMode.KNOWLEDGE
    var documentSnapshot by remember(documents) { mutableStateOf<MemoryGraphSnapshot?>(null) }
    var documentRevision by remember { mutableIntStateOf(0) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var showLabels by rememberSaveable { mutableStateOf(true) }
    var localOnly by rememberSaveable { mutableStateOf(false) }
    var hopDepth by rememberSaveable { mutableIntStateOf(1) }
    var elasticPhysics by rememberSaveable { mutableStateOf(true) }
    var showSettingsBar by rememberSaveable { mutableStateOf(false) }
    var selectedNodeId by rememberSaveable { mutableStateOf<String?>(null) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var hasInitialFit by remember(documents) { mutableStateOf(false) }

    val sim = remember(documents) { ObsidianGraphSimulation() }

    LaunchedEffect(context, if (documents) null else names, mode, documentRevision) {
        try {
            mode.loadGraph(
                loadMemory = {
                    loading = true
                    snapshot = MemoryGraphReads.loadGraph(context, names)
                    skillSuggestions = MemoryGraphReads.loadSkillSuggestions(context)
                },
                loadKnowledge = {
                    MemoryGraphReads.observeKnowledgeGraph(context).collect { documentSnapshot = it }
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (documents && documentSnapshot == null) documentSnapshot = MemoryGraphSnapshot(emptyList(), emptyList(), emptyMap())
            NexoNotice.show(context, "图谱读取失败，请重试", NexoNotice.SHORT)
        } finally {
            loading = false
        }
    }

    EntryBackHandler {
        when {
            showSettingsBar -> showSettingsBar = false
            selectedNodeId != null -> {
                selectedNodeId = null
                localOnly = false
            }
            searchOpen -> {
                searchOpen = false
                searchQuery = ""
            }
            else -> onBack()
        }
    }

    val graphLoading = if (documents) documentSnapshot == null else loading
    val rawGraph = (if (documents) documentSnapshot else snapshot) ?: MemoryGraphSnapshot(emptyList(), emptyList(), emptyMap())

    val filteredGraph = remember(rawGraph, filter, searchQuery, selectedNodeId, localOnly, hopDepth) {
        val allNodesById = rawGraph.nodes.associateBy { it.id }
        val baseEdges = when (filter) {
            GraphFilter.CROSS -> rawGraph.edges.filter { it.crossScope }
            else -> rawGraph.edges
        }
        val baseSeedIds = when (filter) {
            GraphFilter.ALL -> rawGraph.nodes.map { it.id }.toSet()
            GraphFilter.CORE -> rawGraph.nodes.filter {
                it.kind == MemoryGraphNodeKind.CORE || it.tier == MemoryTier.L0_CORE || it.domain == MemoryDomain.USER
            }.map { it.id }.toSet()
            GraphFilter.PROJECT -> rawGraph.nodes.filter {
                it.kind == MemoryGraphNodeKind.PROJECT || it.domain == MemoryDomain.PROJECT || it.scope.startsWith("project:")
            }.map { it.id }.toSet()
            GraphFilter.KNOWLEDGE -> rawGraph.nodes.filter {
                it.kind == MemoryGraphNodeKind.ENTITY || it.domain == MemoryDomain.KNOWLEDGE
            }.map { it.id }.toSet()
            GraphFilter.EXPERIENCE -> rawGraph.nodes.filter {
                it.domain == MemoryDomain.EXPERIENCE
            }.map { it.id }.toSet()
            GraphFilter.CROSS -> baseEdges.flatMap { listOf(it.sourceId, it.targetId) }.toSet()
        }.let { seeded ->
            if (filter == GraphFilter.ALL || filter == GraphFilter.CROSS || documents) seeded
            else {
                val expanded = seeded.toMutableSet()
                rawGraph.edges.forEach { edge ->
                    if (edge.sourceId in seeded || edge.targetId in seeded) {
                        expanded += edge.sourceId
                        expanded += edge.targetId
                    }
                }
                expanded
            }
        }

        val queryTrimmed = searchQuery.trim().lowercase()
        val afterSearchIds = if (queryTrimmed.isEmpty()) baseSeedIds else {
            val matched = rawGraph.nodes.filter { node ->
                node.id in baseSeedIds && (
                    node.label.lowercase().contains(queryTrimmed) ||
                        node.summary.lowercase().contains(queryTrimmed)
                    )
            }.map { it.id }.toSet()
            val expanded = matched.toMutableSet()
            baseEdges.forEach { edge ->
                if (edge.sourceId in matched || edge.targetId in matched) {
                    expanded += edge.sourceId
                    expanded += edge.targetId
                }
            }
            expanded
        }

        val finalIds = if (localOnly && selectedNodeId != null && allNodesById.containsKey(selectedNodeId)) {
            collectNeighborhood(selectedNodeId!!, baseEdges, depth = hopDepth)
        } else {
            afterSearchIds
        }

        val visibleNodes = rawGraph.nodes
            .filter { it.id in finalIds }
            .sortedWith(compareBy<MemoryGraphNode> { it.degree }.thenBy { it.importance })
        val visibleEdges = baseEdges.filter { it.sourceId in finalIds && it.targetId in finalIds }
        Triple(visibleNodes, visibleEdges, allNodesById)
    }

    val visibleNodes = filteredGraph.first
    val visibleEdges = filteredGraph.second
    val allNodesById = filteredGraph.third

    fun baseScalePx(width: Float, height: Float, nodeCount: Int = visibleNodes.size): Float =
        computeBaseScalePx(width, height, nodeCount)

    fun fitToScreen() {
        val n = sim.px.size
        if (n == 0 || canvasSize.width == 0 || canvasSize.height == 0) {
            sim.glideTo(1f, 0f, 0f)
            return
        }
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (i in 0 until n) {
            if (sim.px[i] < minX) minX = sim.px[i]
            if (sim.px[i] > maxX) maxX = sim.px[i]
            if (sim.py[i] < minY) minY = sim.py[i]
            if (sim.py[i] > maxY) maxY = sim.py[i]
        }
        val cx = (minX + maxX) * 0.5f
        val cy = (minY + maxY) * 0.5f
        val baseR = baseScalePx(canvasSize.width.toFloat(), canvasSize.height.toFloat(), n)
        val spanX = (maxX - minX).coerceAtLeast(0.32f)
        val spanY = (maxY - minY).coerceAtLeast(0.32f)
        val fitZoomX = (canvasSize.width * 0.80f) / (spanX * baseR)
        val fitZoomY = (canvasSize.height * 0.66f) / (spanY * baseR)
        val fitZoom = min(fitZoomX, fitZoomY).coerceIn(0.45f, 1.85f)
        sim.glideTo(
            zoomTo = fitZoom,
            panXTo = -cx * baseR * fitZoom,
            panYTo = -cy * baseR * fitZoom,
        )
    }

    LaunchedEffect(sim, visibleNodes, visibleEdges, rawGraph.positions) {
        sim.syncGraph(visibleNodes, visibleEdges, rawGraph.positions)
    }

    // Smooth initial fit + automatic smooth fit whenever filter or localOnly changes
    LaunchedEffect(sim, canvasSize, visibleNodes.isNotEmpty()) {
        if (!hasInitialFit && visibleNodes.isNotEmpty() && canvasSize.width > 0 && canvasSize.height > 0) {
            hasInitialFit = true
            fitToScreen()
        }
    }
    LaunchedEffect(filter, localOnly) {
        if (hasInitialFit && visibleNodes.isNotEmpty() && canvasSize.width > 0 && canvasSize.height > 0) {
            sim.syncGraph(visibleNodes, visibleEdges, rawGraph.positions)
            fitToScreen()
        }
    }

    NexoFrameEffect(running = sim.active) { deltaNanos ->
        val dt = (deltaNanos / 1_000_000_000f).coerceIn(0.001f, 0.034f)
        sim.active = sim.step(dt, elasticPhysics)
    }

    val spotlightSet = remember(selectedNodeId, visibleEdges, hopDepth) {
        selectedNodeId?.let { id -> collectNeighborhood(id, visibleEdges, depth = hopDepth) }
    }
    val spotlightStrength by animateFloatAsState(
        targetValue = if (spotlightSet != null) 1f else 0f,
        animationSpec = tween(durationMillis = 220),
        label = "spotlight",
    )

    val selectedNode = selectedNodeId?.let { allNodesById[it] }
    val selectedNeighbors = remember(selectedNodeId, rawGraph.edges, allNodesById) {
        val id = selectedNodeId ?: return@remember emptyList()
        rawGraph.edges.mapNotNull { edge ->
            when {
                edge.sourceId == id -> allNodesById[edge.targetId]?.let { GraphNeighborChip(it, edge.relation, edge.crossScope) }
                edge.targetId == id -> allNodesById[edge.sourceId]?.let {
                    val label = if (documents && edge.relation == "引用") "被引用于" else edge.relation
                    GraphNeighborChip(it, label, edge.crossScope)
                }
                else -> null
            }
        }.distinctBy { it.node.id }
    }

    fun focusOnNode(nodeId: String) {
        selectedNodeId = nodeId
        val idx = sim.indexById[nodeId] ?: return
        if (canvasSize.width > 0 && canvasSize.height > 0) {
            val targetZ = sim.zoom.coerceAtLeast(1.18f)
            val baseR = baseScalePx(canvasSize.width.toFloat(), canvasSize.height.toFloat(), sim.px.size)
            val yOffsetShift = -canvasSize.height * 0.08f
            sim.glideTo(
                zoomTo = targetZ,
                panXTo = -sim.px[idx] * baseR * targetZ,
                panYTo = -sim.py[idx] * baseR * targetZ + yOffsetShift,
            )
        }
    }

    fun rebuildGraph() {
        if (documents) {
            documentRevision++
            return
        }
        if (rebuilding) return
        rebuilding = true
        scope.launch {
            try {
                snapshot = MemoryGraphReads.rebuildGraph(context, names)
                skillSuggestions = MemoryGraphReads.loadSkillSuggestions(context)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                NexoNotice.show(context, "图谱重建失败，请重试", NexoNotice.SHORT)
            } finally {
                rebuilding = false
            }
        }
    }

    val canvasBackground = if (isDark) Color(0xFF0A0D14) else Color(0xFFF5F7FB)
    val labelNormalColor = if (isDark) Color(0xFFB7C2D4) else Color(0xFF475569)
    val labelFocusColor = if (isDark) Color(0xFFF3F6FC) else Color(0xFF0F172A)
    val baseEdgeColor = if (isDark) Color(0xFF3A4458) else Color(0xFFCBD5E1)
    val crossEdgeColor = Color(0xFF2DD4BF)

    val measuredText = remember(visibleNodes, visibleEdges, isDark) {
        val normalMap = HashMap<String, TextLayoutResult>(visibleNodes.size)
        val selectedMap = HashMap<String, TextLayoutResult>(visibleNodes.size)
        for (node in visibleNodes) {
            val shortLabel = if (node.label.length > 14) node.label.take(13) + "…" else node.label
            normalMap[node.id] = textMeasurer.measure(
                text = shortLabel,
                style = TextStyle(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
            )
            selectedMap[node.id] = textMeasurer.measure(
                text = shortLabel,
                style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
            )
        }
        val relMap = HashMap<String, TextLayoutResult>()
        for (edge in visibleEdges) {
            val r = edge.relation.trim()
            if (r.isNotEmpty() && !relMap.containsKey(r)) {
                val shortRel = if (r.length > 10) r.take(9) + "…" else r
                relMap[r] = textMeasurer.measure(
                    text = shortRel,
                    style = TextStyle(fontSize = 9.5.sp, fontWeight = FontWeight.Medium),
                )
            }
        }
        MeasuredGraphText(normalMap, selectedMap, relMap)
    }

    val backgroundBrush = remember(canvasSize, isDark) {
        val w = canvasSize.width.toFloat().coerceAtLeast(1f)
        val h = canvasSize.height.toFloat().coerceAtLeast(1f)
        Brush.radialGradient(
            colors = if (isDark) listOf(Color(0xFF151E30), canvasBackground)
            else listOf(Color(0xFFFFFFFF), canvasBackground),
            center = Offset(w * 0.5f, h * 0.44f),
            radius = maxOf(w, h) * 0.72f,
        )
    }

    val latestNodes by rememberUpdatedState(visibleNodes)
    val latestOnSelectNode by rememberUpdatedState<(String?) -> Unit> { id ->
        if (id != null) {
            focusOnNode(id)
        } else {
            selectedNodeId = null
            localOnly = false
        }
    }
    val latestOnFit by rememberUpdatedState { fitToScreen() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(canvasBackground),
    ) {
        if (visibleNodes.isNotEmpty()) {
            val reusablePlacedLabels = remember { ArrayList<LabelBox>(64) }
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { canvasSize = it }
                    .pointerInput(sim) {
                        var lastTapMs = 0L
                        var lastTapWasBg = false
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            sim.stopMotion()
                            val startPos = down.position
                            val downMs = System.currentTimeMillis()
                            val nodes = latestNodes
                            val baseR = computeBaseScalePx(size.width.toFloat(), size.height.toFloat(), nodes.size)
                            val cx = size.width * 0.5f + sim.panX
                            val cy = size.height * 0.5f + sim.panY

                            var hitIdx = -1
                            for (i in nodes.lastIndex downTo 0) {
                                if (i >= sim.px.size) continue
                                val sx = cx + sim.px[i] * baseR * sim.zoom
                                val sy = cy + sim.py[i] * baseR * sim.zoom
                                val r = (nodeRadiusPx(nodes[i], sim.zoom) + 22f).coerceAtLeast(32f)
                                if (hypot(startPos.x - sx, startPos.y - sy) <= r) {
                                    hitIdx = i
                                    break
                                }
                            }

                            var mode = 0
                            var lastMoveNs = System.nanoTime()
                            var vx = 0f
                            var vy = 0f

                            do {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) break

                                if (pressed.size >= 2) {
                                    if (mode != 3) {
                                        mode = 3
                                        sim.draggedIndex = -1
                                    }
                                    val zoomChange = event.calculateZoom()
                                    val panDelta = event.calculatePan()
                                    val centroid = event.calculateCentroid(useCurrent = true)
                                    val oldZ = sim.zoom
                                    val newZ = (oldZ * zoomChange).coerceIn(0.25f, 4.5f)
                                    val scx = size.width * 0.5f
                                    val scy = size.height * 0.5f
                                    val ratio = newZ / oldZ
                                    sim.panX = (sim.panX + scx - centroid.x) * ratio - (scx - centroid.x) + panDelta.x
                                    sim.panY = (sim.panY + scy - centroid.y) * ratio - (scy - centroid.y) + panDelta.y
                                    sim.zoom = newZ
                                    vx = 0f; vy = 0f
                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                } else {
                                    val ch = pressed.first()
                                    val delta = ch.position - ch.previousPosition
                                    val totalDist = hypot(ch.position.x - startPos.x, ch.position.y - startPos.y)
                                    if (mode == 0 && totalDist > viewConfiguration.touchSlop) {
                                        mode = if (hitIdx >= 0) 2 else 1
                                        if (mode == 2) {
                                            sim.draggedIndex = hitIdx
                                            selectedNodeId = nodes[hitIdx].id
                                            sim.wakePhysics()
                                        }
                                    }
                                    when (mode) {
                                        1 -> {
                                            sim.panX += delta.x
                                            sim.panY += delta.y
                                            val nowNs = System.nanoTime()
                                            val dt = ((nowNs - lastMoveNs) / 1_000_000_000f).coerceIn(0.004f, 0.05f)
                                            lastMoveNs = nowNs
                                            vx = vx * 0.45f + (delta.x / dt) * 0.55f
                                            vy = vy * 0.45f + (delta.y / dt) * 0.55f
                                            if (ch.positionChanged()) ch.consume()
                                        }
                                        2 -> {
                                            val idx = sim.draggedIndex
                                            if (idx in sim.px.indices) {
                                                val scaleDiv = (baseR * sim.zoom).coerceAtLeast(1f)
                                                sim.px[idx] += delta.x / scaleDiv
                                                sim.py[idx] += delta.y / scaleDiv
                                                sim.physicsTick++
                                                sim.wakePhysics()
                                            }
                                            if (ch.positionChanged()) ch.consume()
                                        }
                                    }
                                }
                            } while (true)

                            sim.draggedIndex = -1
                            if (mode == 2) {
                                sim.wakePhysics()
                            } else if (mode == 1) {
                                val speed = hypot(vx, vy)
                                if (speed > 180f) {
                                    sim.flingVx = vx.coerceIn(-4800f, 4800f)
                                    sim.flingVy = vy.coerceIn(-4800f, 4800f)
                                    sim.active = true
                                }
                            } else if (mode == 0) {
                                if (hitIdx >= 0 && hitIdx < nodes.size) {
                                    latestOnSelectNode(nodes[hitIdx].id)
                                    lastTapWasBg = false
                                } else {
                                    if (lastTapWasBg && (downMs - lastTapMs) < 300L) {
                                        latestOnFit()
                                        lastTapWasBg = false
                                    } else {
                                        latestOnSelectNode(null)
                                        lastTapWasBg = true
                                        lastTapMs = downMs
                                    }
                                }
                            }
                        }
                    },
            ) {
                @Suppress("UNUSED_VARIABLE")
                val tickObserver = sim.physicsTick
                val curZoom = sim.zoom
                val curPanX = sim.panX
                val curPanY = sim.panY

                drawRect(brush = backgroundBrush)

                val n = min(visibleNodes.size, sim.px.size)
                if (n == 0) return@Canvas
                val baseR = computeBaseScalePx(size.width, size.height, n)
                val cx = size.width * 0.5f + curPanX
                val cy = size.height * 0.5f + curPanY
                val focusDimAlpha = 1f - 0.85f * spotlightStrength

                // 1. Draw all edges smoothly with straight hardware-accelerated AA lines
                for (edge in visibleEdges) {
                    val u = sim.indexById[edge.sourceId] ?: continue
                    val v = sim.indexById[edge.targetId] ?: continue
                    if (u >= n || v >= n) continue
                    val sx = cx + sim.px[u] * baseR * curZoom
                    val sy = cy + sim.py[u] * baseR * curZoom
                    val ex = cx + sim.px[v] * baseR * curZoom
                    val ey = cy + sim.py[v] * baseR * curZoom

                    if ((sx < -60f && ex < -60f) || (sx > size.width + 60f && ex > size.width + 60f) ||
                        (sy < -60f && ey < -60f) || (sy > size.height + 60f && ey > size.height + 60f)
                    ) continue

                    val touchesSelected = selectedNodeId != null &&
                        (edge.sourceId == selectedNodeId || edge.targetId == selectedNodeId)
                    val inSpotlight = spotlightSet == null ||
                        (edge.sourceId in spotlightSet && edge.targetId in spotlightSet)

                    val edgeColor = when {
                        touchesSelected -> if (edge.crossScope) crossEdgeColor else scheme.primary
                        edge.crossScope -> crossEdgeColor
                        else -> baseEdgeColor
                    }
                    val alpha = when {
                        touchesSelected -> 0.90f
                        spotlightSet != null && !inSpotlight -> 0.08f
                        spotlightSet != null -> 0.50f
                        edge.crossScope -> 0.72f
                        else -> 0.48f
                    }
                    if (touchesSelected) {
                        drawLine(
                            color = edgeColor.copy(alpha = 0.16f),
                            start = Offset(sx, sy),
                            end = Offset(ex, ey),
                            strokeWidth = 7.5f,
                            cap = StrokeCap.Round,
                        )
                    }
                    drawLine(
                        color = edgeColor.copy(alpha = alpha),
                        start = Offset(sx, sy),
                        end = Offset(ex, ey),
                        strokeWidth = if (touchesSelected) 2.2f else if (edge.crossScope) 1.7f else 1.25f,
                        cap = StrokeCap.Round,
                    )

                    if (touchesSelected && showLabels && curZoom >= 0.72f) {
                        val relLayout = measuredText.edgeRelations[edge.relation]
                        if (relLayout != null) {
                            val mx = (sx + ex) * 0.5f - relLayout.size.width * 0.5f
                            val my = (sy + ey) * 0.5f - relLayout.size.height * 0.5f
                            if (mx in 8f..(size.width - relLayout.size.width - 8f) &&
                                my in 8f..(size.height - relLayout.size.height - 8f)
                            ) {
                                drawRoundRect(
                                    color = canvasBackground.copy(alpha = 0.88f),
                                    topLeft = Offset(mx - 5f, my - 2f),
                                    size = Size(relLayout.size.width + 10f, relLayout.size.height + 4f),
                                    cornerRadius = CornerRadius(6f, 6f),
                                )
                                drawText(relLayout, color = edgeColor, topLeft = Offset(mx, my))
                            }
                        }
                    }
                }

                // 2. Draw all nodes with Obsidian cutout rim + subtle ambient halo
                for (i in 0 until n) {
                    val node = visibleNodes[i]
                    val nx = cx + sim.px[i] * baseR * curZoom
                    val ny = cy + sim.py[i] * baseR * curZoom
                    val radius = nodeRadiusPx(node, curZoom) * if (node.id == selectedNodeId) 1.26f else 1f
                    if (nx + radius * 3f < 0f || nx - radius * 3f > size.width ||
                        ny + radius * 3f < 0f || ny - radius * 3f > size.height
                    ) continue

                    val isSelected = node.id == selectedNodeId
                    val isSpotlight = spotlightSet == null || node.id in spotlightSet
                    val hub = isScopeHub(node)
                    val baseColor = nodeColor(node, scheme.primary)
                    val nodeAlpha = if (isSpotlight) 1f else focusDimAlpha
                    val center = Offset(nx, ny)

                    if (isSelected || (isSpotlight && (hub || node.degree >= 4))) {
                        drawCircle(
                            color = baseColor.copy(alpha = if (isSelected) 0.14f else 0.08f),
                            radius = radius * if (isSelected) 2.35f else 1.8f,
                            center = center,
                        )
                        drawCircle(
                            color = baseColor.copy(alpha = if (isSelected) 0.24f else 0.14f),
                            radius = radius * if (isSelected) 1.60f else 1.35f,
                            center = center,
                        )
                    }

                    drawCircle(
                        color = canvasBackground.copy(alpha = nodeAlpha * 0.92f),
                        radius = radius + 2.4f,
                        center = center,
                    )

                    if (hub) {
                        drawCircle(
                            color = baseColor.copy(alpha = nodeAlpha * 0.45f),
                            radius = radius + 4.5f,
                            center = center,
                            style = Stroke(width = 1.6f),
                        )
                    }

                    drawCircle(
                        color = baseColor.copy(alpha = nodeAlpha),
                        radius = radius,
                        center = center,
                    )

                    if (isSelected) {
                        drawCircle(
                            color = Color.White.copy(alpha = 0.92f),
                            radius = radius + 1.5f,
                            center = center,
                            style = Stroke(width = 2.0f),
                        )
                    }
                }

                // 3. Draw de-collided labels in priority order (Selected -> Spotlight -> Hubs -> High Degree)
                if (showLabels) {
                    reusablePlacedLabels.clear()
                    for (pass in 0..2) {
                        for (i in n - 1 downTo 0) {
                            val node = visibleNodes[i]
                            val isSelected = node.id == selectedNodeId
                            val isSpotlight = spotlightSet != null && node.id in spotlightSet
                            val isHub = isScopeHub(node) || node.degree >= 3
                            val matchesPass = when (pass) {
                                0 -> isSelected || isSpotlight
                                1 -> !isSelected && !isSpotlight && isHub && (spotlightSet == null || curZoom >= 1.0f)
                                else -> !isSelected && !isSpotlight && !isHub && spotlightSet == null &&
                                    (curZoom >= 0.88f || (curZoom >= 0.62f && node.degree >= 2))
                            }
                            if (!matchesPass) continue

                            val nx = cx + sim.px[i] * baseR * curZoom
                            val ny = cy + sim.py[i] * baseR * curZoom
                            val radius = nodeRadiusPx(node, curZoom) * if (isSelected) 1.26f else 1f
                            val layout = (if (isSelected) measuredText.nodeSelected[node.id] else measuredText.nodeNormal[node.id])
                                ?: continue
                            val lw = layout.size.width.toFloat()
                            val lh = layout.size.height.toFloat()
                            val lx = nx - lw * 0.5f
                            val ly = ny + radius + 5f
                            if (lx < 4f || ly < 4f || lx + lw > size.width - 4f || ly + lh > size.height - 4f) continue

                            val box = LabelBox(lx, ly, lx + lw, ly + lh)
                            if (!isSelected && reusablePlacedLabels.any { it.intersects(box) }) continue
                            reusablePlacedLabels.add(box)

                            val textColor = when {
                                isSelected || isSpotlight -> labelFocusColor
                                spotlightSet != null -> labelNormalColor.copy(alpha = 0.25f)
                                else -> labelNormalColor
                            }
                            drawText(layout, color = textColor, topLeft = Offset(lx, ly))
                        }
                    }
                }
            }
        } else if (!graphLoading) {
            MemoryGraphEmptyState(
                isFiltered = (!documents && filter != GraphFilter.ALL) || searchQuery.isNotBlank(),
                documents = documents,
                rebuilding = !documents && rebuilding,
                glass = glass,
                onResetFilter = {
                    if (!documents) filter = GraphFilter.ALL
                    searchQuery = ""
                    localOnly = false
                },
                onRebuild = { rebuildGraph() },
            )
        }

        if (graphLoading) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                NexoPageLoadingIndicator(size = 28.dp)
            }
        }

        MemoryGraphTopHud(
            state = GraphHudState(
                mode = mode,
                visibleNodeCount = visibleNodes.size,
                visibleEdgeCount = visibleEdges.size,
                filter = filter,
                searchOpen = searchOpen,
                searchQuery = searchQuery,
                showSettingsBar = showSettingsBar,
                showLabels = showLabels,
                elasticPhysics = elasticPhysics,
                hopDepth = hopDepth,
                localOnly = localOnly,
                hasSelectedNode = selectedNode != null,
                rebuilding = !documents && rebuilding,
            ),
            glass = glass,
            onBack = onBack,
            onSelectFilter = { filter = it },
            onOpenSearch = { searchOpen = true },
            onCloseSearch = { searchOpen = false; searchQuery = "" },
            onSearchQueryChange = { next ->
                searchQuery = next
                rawGraph.nodes.firstOrNull {
                    next.isNotBlank() && it.label.lowercase().contains(next.trim().lowercase())
                }?.let { focusOnNode(it.id) }
            },
            onToggleSettingsBar = { showSettingsBar = !showSettingsBar },
            onToggleLabels = { showLabels = it },
            onToggleElastic = { elasticPhysics = it },
            onSelectHopDepth = { hopDepth = it },
            onToggleLocalOnly = { if (selectedNode != null) localOnly = it },
            onResetLayout = { sim.resetPositions(); fitToScreen(); showSettingsBar = false },
            onRebuildGraph = { showSettingsBar = false; rebuildGraph() },
            modifier = Modifier.align(Alignment.TopCenter),
        )

        if (selectedNode == null && visibleNodes.isNotEmpty() && !graphLoading) {
            MemoryGraphMicroDock(
                skillSuggestions = if (documents) emptyList() else skillSuggestions,
                glass = glass,
                onFitToScreen = { fitToScreen() },
                modifier = Modifier.align(Alignment.BottomEnd),
            )
        }

        AnimatedVisibility(
            visible = selectedNode != null,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            enter = slideInVertically { it / 2 } + fadeIn(),
            exit = slideOutVertically { it / 2 } + fadeOut(),
        ) {
            selectedNode?.let { node ->
                MemoryGraphInspectorSheet(
                    node = node,
                    neighbors = selectedNeighbors,
                    names = names,
                    localOnly = localOnly,
                    glass = glass,
                    onDismiss = {
                        selectedNodeId = null
                        localOnly = false
                    },
                    onFocusNeighbor = { focusOnNode(it) },
                    onOpenEntry = onOpenEntry,
                    onOpenKnowledgeDocument = onOpenKnowledgeDocument,
                    onToggleLocalOnly = { localOnly = !localOnly },
                )
            }
        }
    }
}

private fun computeBaseScalePx(width: Float, height: Float, nodeCount: Int): Float {
    val minDim = min(width, height)
    val densityScale = when {
        nodeCount <= 8 -> 0.46f
        nodeCount <= 20 -> 0.46f + (nodeCount - 8) * 0.015f
        else -> (0.64f + sqrt((nodeCount - 20).toFloat()) * 0.085f).coerceAtMost(1.35f)
    }
    return minDim * densityScale
}

private fun collectNeighborhood(
    rootId: String,
    edges: List<MemoryGraphEdge>,
    depth: Int,
): Set<String> {
    val visited = linkedSetOf(rootId)
    var frontier = setOf(rootId)
    repeat(depth.coerceIn(1, 2)) {
        val next = linkedSetOf<String>()
        for (edge in edges) {
            if (edge.sourceId in frontier && visited.add(edge.targetId)) next += edge.targetId
            if (edge.targetId in frontier && visited.add(edge.sourceId)) next += edge.sourceId
        }
        frontier = next
        if (frontier.isEmpty()) return visited
    }
    return visited
}
