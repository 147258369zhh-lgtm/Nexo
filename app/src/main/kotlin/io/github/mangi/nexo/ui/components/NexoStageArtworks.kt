package io.github.mangi.nexo.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

internal val NexoParticleStageKind.isExtendedArtwork: Boolean
    get() = when (this) {
        NexoParticleStageKind.CELESTIAL_LOTUS_CAUSTICS,
        NexoParticleStageKind.KLEIN_TORUS_VORTEX,
        NexoParticleStageKind.SUPERNOVA_PULSAR_JET,
        NexoParticleStageKind.BIOLUM_JELLYFISH_NEBULA,
        NexoParticleStageKind.ICOSAHEDRAL_DYSON_SWARM,
        NexoParticleStageKind.GALACTIC_SPIRAL_COLLISION,
        NexoParticleStageKind.CHRONO_ASTROLABE_ORRERY,
        NexoParticleStageKind.CYMATIC_CHLADNI_RESONANCE,
        -> true
        else -> false
    }

internal fun buildExtendedStagePalette(
    kind: NexoParticleStageKind,
    dark: Boolean,
    coreInk: Color,
    rimInk: Color,
    mistInk: Color,
): StagePalette = when (kind) {
    NexoParticleStageKind.CELESTIAL_LOTUS_CAUSTICS -> {
        val a = if (dark) Color(0xFF5EEAD4) else Color(0xFF0D9488)
        val b = if (dark) Color(0xFFF472B6) else Color(0xFFDB2777)
        val c = if (dark) Color(0xFFFDE047) else Color(0xFFD97706)
        StagePalette(
            isDark = dark, coreInk = coreInk, rimInk = rimInk, mistInk = mistInk,
            accentA = a, accentB = b, accentC = c,
            streamAccent = if (dark) Color(0xFFFEF08A) else Color(0xFFD97706),
            haloCenter = b.copy(alpha = if (dark) 0.19f else 0.14f),
            haloOuter = a.copy(alpha = if (dark) 0.08f else 0.05f),
        )
    }
    NexoParticleStageKind.KLEIN_TORUS_VORTEX -> {
        val a = if (dark) Color(0xFF34D399) else Color(0xFF059669)
        val b = if (dark) Color(0xFF38BDF8) else Color(0xFF0284C7)
        val c = if (dark) Color(0xFFC084FC) else Color(0xFF9333EA)
        StagePalette(
            isDark = dark, coreInk = coreInk, rimInk = rimInk, mistInk = mistInk,
            accentA = a, accentB = b, accentC = c,
            streamAccent = if (dark) Color(0xFF99F6E4) else Color(0xFF0891B2),
            haloCenter = b.copy(alpha = if (dark) 0.20f else 0.14f),
            haloOuter = c.copy(alpha = if (dark) 0.08f else 0.05f),
        )
    }
    NexoParticleStageKind.SUPERNOVA_PULSAR_JET -> {
        val a = if (dark) Color(0xFF60A5FA) else Color(0xFF2563EB)
        val b = if (dark) Color(0xFFA855F7) else Color(0xFF7C3AED)
        val c = if (dark) Color(0xFF67E8F9) else Color(0xFF0891B2)
        StagePalette(
            isDark = dark, coreInk = coreInk, rimInk = rimInk, mistInk = mistInk,
            accentA = a, accentB = b, accentC = c,
            streamAccent = if (dark) Color(0xFFE0F2FE) else Color(0xFF0284C7),
            haloCenter = a.copy(alpha = if (dark) 0.21f else 0.15f),
            haloOuter = b.copy(alpha = if (dark) 0.08f else 0.05f),
        )
    }
    NexoParticleStageKind.BIOLUM_JELLYFISH_NEBULA -> {
        val a = if (dark) Color(0xFF22D3EE) else Color(0xFF0891B2)
        val b = if (dark) Color(0xFFFB7185) else Color(0xFFE11D48)
        val c = if (dark) Color(0xFF818CF8) else Color(0xFF4F46E5)
        StagePalette(
            isDark = dark, coreInk = coreInk, rimInk = rimInk, mistInk = mistInk,
            accentA = a, accentB = b, accentC = c,
            streamAccent = if (dark) Color(0xFFFDA4AF) else Color(0xFFF43F5E),
            haloCenter = a.copy(alpha = if (dark) 0.20f else 0.14f),
            haloOuter = b.copy(alpha = if (dark) 0.08f else 0.05f),
        )
    }
    NexoParticleStageKind.ICOSAHEDRAL_DYSON_SWARM -> {
        val a = if (dark) Color(0xFFFBBF24) else Color(0xFFD97706)
        val b = if (dark) Color(0xFF38BDF8) else Color(0xFF0284C7)
        val c = if (dark) Color(0xFFFB923C) else Color(0xFFEA580C)
        StagePalette(
            isDark = dark, coreInk = coreInk, rimInk = rimInk, mistInk = mistInk,
            accentA = a, accentB = b, accentC = c,
            streamAccent = if (dark) Color(0xFFFEF3C7) else Color(0xFFB45309),
            haloCenter = a.copy(alpha = if (dark) 0.22f else 0.15f),
            haloOuter = b.copy(alpha = if (dark) 0.07f else 0.05f),
        )
    }
    NexoParticleStageKind.GALACTIC_SPIRAL_COLLISION -> {
        val a = if (dark) Color(0xFF60A5FA) else Color(0xFF2563EB)
        val b = if (dark) Color(0xFFF472B6) else Color(0xFFDB2777)
        val c = if (dark) Color(0xFFFEF08A) else Color(0xFFD97706)
        StagePalette(
            isDark = dark, coreInk = coreInk, rimInk = rimInk, mistInk = mistInk,
            accentA = a, accentB = b, accentC = c,
            streamAccent = if (dark) Color(0xFFFEF9C3) else Color(0xFFB45309),
            haloCenter = c.copy(alpha = if (dark) 0.19f else 0.14f),
            haloOuter = a.copy(alpha = if (dark) 0.08f else 0.05f),
        )
    }
    NexoParticleStageKind.CHRONO_ASTROLABE_ORRERY -> {
        val a = if (dark) Color(0xFFF59E0B) else Color(0xFFB45309)
        val b = if (dark) Color(0xFF2DD4BF) else Color(0xFF0D9488)
        val c = if (dark) Color(0xFFE2E8F0) else Color(0xFF475569)
        StagePalette(
            isDark = dark, coreInk = coreInk, rimInk = rimInk, mistInk = mistInk,
            accentA = a, accentB = b, accentC = c,
            streamAccent = if (dark) Color(0xFFFDE68A) else Color(0xFFD97706),
            haloCenter = a.copy(alpha = if (dark) 0.19f else 0.13f),
            haloOuter = b.copy(alpha = if (dark) 0.07f else 0.05f),
        )
    }
    else -> {
        // CYMATIC_CHLADNI_RESONANCE
        val a = if (dark) Color(0xFF7DD3FC) else Color(0xFF0284C7)
        val b = if (dark) Color(0xFF818CF8) else Color(0xFF4F46E5)
        val c = if (dark) Color(0xFF34D399) else Color(0xFF059669)
        StagePalette(
            isDark = dark, coreInk = coreInk, rimInk = rimInk, mistInk = mistInk,
            accentA = a, accentB = b, accentC = c,
            streamAccent = if (dark) Color(0xFFBAE6FD) else Color(0xFF0369A1),
            haloCenter = b.copy(alpha = if (dark) 0.19f else 0.14f),
            haloOuter = c.copy(alpha = if (dark) 0.07f else 0.05f),
        )
    }
}

private val PHI = ((1.0 + sqrt(5.0)) * 0.5).toFloat()
private val ICO_NORM = sqrt(1f + PHI * PHI)

private val ICO_VERTS: FloatArray = floatArrayOf(
    -1f,  PHI, 0f,   1f,  PHI, 0f,  -1f, -PHI, 0f,   1f, -PHI, 0f,
     0f, -1f,  PHI,  0f,  1f,  PHI,  0f, -1f, -PHI,  0f,  1f, -PHI,
     PHI, 0f, -1f,   PHI, 0f,  1f,  -PHI, 0f, -1f,  -PHI, 0f,  1f,
).map { (it / ICO_NORM) * 0.92f }.toFloatArray()

private val ICO_FACES: IntArray = intArrayOf(
    0, 11, 5,  0, 5, 1,   0, 1, 7,   0, 7, 10,  0, 10, 11,
    1, 5, 9,   5, 11, 4,  11, 10, 2, 10, 7, 6,  7, 1, 8,
    3, 9, 4,   3, 4, 2,   3, 2, 6,   3, 6, 8,   3, 8, 9,
    4, 9, 5,   2, 4, 11,  6, 2, 10,  8, 6, 7,   9, 8, 1,
)

internal val ICO_EDGES: IntArray = run {
    val seen = LinkedHashSet<Long>(30)
    val out = ArrayList<Int>(60)
    for (f in 0 until ICO_FACES.size step 3) {
        val tri = intArrayOf(ICO_FACES[f], ICO_FACES[f + 1], ICO_FACES[f + 2])
        for (k in 0..2) {
            val a = minOf(tri[k], tri[(k + 1) % 3])
            val b = maxOf(tri[k], tri[(k + 1) % 3])
            val key = (a.toLong() shl 16) or b.toLong()
            if (seen.add(key)) {
                out += a
                out += b
            }
        }
    }
    out.toIntArray()
}

private fun projectIcoVertex(index: Int, t: Float, out: FloatArray) {
    val o = index * 3
    project3DPoint(
        ICO_VERTS[o], ICO_VERTS[o + 1], ICO_VERTS[o + 2],
        rotY = t * 0.36f,
        rotX = 0.42f + sin(t * 0.27f) * 0.20f,
        rotZ = cos(t * 0.21f) * 0.16f,
        out = out,
    )
}

internal fun projectExtendedStagePoint(
    kind: NexoParticleStageKind,
    model: NexoParticleFieldModel,
    i: Int,
    t: Float,
    p: FloatArray,
    pB: FloatArray,
) {
    when (kind) {
        NexoParticleStageKind.CELESTIAL_LOTUS_CAUSTICS ->
            projectLotusPetalPoint(model.paramV[i].toInt(), model.paramU[i], model.normZ[i], t, p)
        NexoParticleStageKind.KLEIN_TORUS_VORTEX ->
            projectHopfTorusPoint(model.paramU[i], model.paramV[i], model.normZ[i], t, p)
        NexoParticleStageKind.SUPERNOVA_PULSAR_JET ->
            projectPulsarPoint(model.paramV[i].toInt(), model.paramU[i], model.normZ[i], t, p)
        NexoParticleStageKind.BIOLUM_JELLYFISH_NEBULA ->
            projectJellyfishPoint(model.paramV[i].toInt(), model.paramU[i], model.normZ[i], t, p)
        NexoParticleStageKind.ICOSAHEDRAL_DYSON_SWARM -> {
            val tag = model.paramV[i].toInt()
            if (tag in 0 until (ICO_EDGES.size / 2)) {
                projectIcoVertex(ICO_EDGES[tag * 2], t, p)
                projectIcoVertex(ICO_EDGES[tag * 2 + 1], t, pB)
                val u = model.paramU[i]
                p[0] += (pB[0] - p[0]) * u
                p[1] += (pB[1] - p[1]) * u
                p[2] += (pB[2] - p[2]) * u
            } else if (tag < 0) {
                projectDysonRingPoint(-tag - 1, model.paramU[i], t, p)
            } else {
                project3DPoint(model.normX[i], model.normY[i], model.normZ[i], -t * 0.65f, t * 0.35f, 0f, p)
            }
        }
        NexoParticleStageKind.GALACTIC_SPIRAL_COLLISION ->
            projectGalaxyPoint(model.paramV[i].toInt(), model.paramU[i], model.normZ[i], t, p)
        NexoParticleStageKind.CHRONO_ASTROLABE_ORRERY ->
            projectAstrolabePoint(model.paramV[i].toInt(), model.paramU[i], model.normZ[i], t, p)
        NexoParticleStageKind.CYMATIC_CHLADNI_RESONANCE ->
            projectChladniPoint(model.paramU[i], model.paramV[i], t, p)
        else -> {
            p[0] = model.normX[i]
            p[1] = model.normY[i]
            p[2] = model.normZ[i]
        }
    }
}

private fun projectLotusPetalPoint(tierIdx: Int, theta: Float, radial: Float, t: Float, out: FloatArray) {
    val petals = when (tierIdx) { 0 -> 6; 1 -> 10; else -> 14 }
    val dir = if (tierIdx % 2 == 0) 1f else -1f
    val spin = t * (0.28f - tierIdx * 0.06f) * dir
    val a = theta + spin
    val breath = 0.88f + 0.14f * sin(t * 1.15f - tierIdx * 0.7f)
    val petalWave = abs(sin(petals * theta * 0.5f))
    val rMax = (0.42f + tierIdx * 0.30f) * breath
    val r = radial * rMax * (0.58f + 0.42f * petalWave)
    val cupLift = -0.34f * (1f - radial * 0.72f) + 0.24f * (radial * radial) * petalWave - tierIdx * 0.06f
    project3DPoint(cos(a) * r, cupLift, sin(a) * r, sin(t * 0.22f) * 0.24f, 0.74f + cos(t * 0.28f) * 0.10f, 0f, out)
}

private fun projectHopfTorusPoint(s: Float, phi: Float, eta: Float, t: Float, out: FloatArray) {
    // Stereographic Hopf fibration S^3 -> R^3 turning smoothly inside-out
    val sAnim = s + t * 0.62f
    val phiAnim = phi + t * 0.34f
    val cEta = cos(eta)
    val sEta = sin(eta)
    val x1 = cos(sAnim) * cEta
    val x2 = sin(sAnim) * cEta
    val x3 = cos(sAnim + phiAnim) * sEta
    val x4 = sin(sAnim + phiAnim) * sEta
    val denom = (1.92f - x4).coerceAtLeast(0.45f)
    val scale = 1.04f / denom
    project3DPoint(x1 * scale, x2 * scale, x3 * scale, t * 0.24f, 0.58f + sin(t * 0.31f) * 0.18f, -0.22f, out)
}

private fun projectPulsarPoint(mode: Int, u: Float, aux: Float, t: Float, out: FloatArray) {
    val tiltZ = -0.34f + sin(t * 0.45f) * 0.12f
    val rotY = t * 0.78f
    when (mode) {
        // 0: Twin relativistic polar jets
        0 -> {
            val dir = if (aux >= 0f) 1f else -1f
            val h = u.coerceIn(0.06f, 1.05f)
            val jetR = (0.04f + 0.16f * h * h) * (0.85f + 0.22f * sin(h * 11f - t * 5.2f))
            val swirl = h * 9.5f - t * 4.8f + abs(aux) * 2f * PI.toFloat()
            project3DPoint(cos(swirl) * jetR, -dir * h * 1.02f, sin(swirl) * jetR, rotY * 0.4f, 0.26f, tiltZ, out)
        }
        // 1..6: Dipole magnetic field lines r = R * sin^2(theta)
        in 1..6 -> {
            val phi = ((mode - 1).toFloat() / 6f) * 2f * PI.toFloat()
            val theta = u.coerceIn(0.14f, PI.toFloat() - 0.14f)
            val sT = sin(theta)
            val rField = 0.96f * sT * sT
            val x = rField * sT * cos(phi)
            val y = rField * cos(theta)
            val z = rField * sT * sin(phi)
            project3DPoint(x, y, z, rotY, 0.28f, tiltZ, out)
        }
        // 7: Equatorial accretion ring
        else -> {
            val spin = u + t * 1.15f
            val r = 0.55f + aux * 0.48f
            project3DPoint(cos(spin) * r, sin(spin * 2f) * 0.04f, sin(spin) * r, rotY * 0.35f, 1.12f, tiltZ, out)
        }
    }
}

private fun projectJellyfishPoint(mode: Int, u: Float, aux: Float, t: Float, out: FloatArray) {
    val pulse = sin(t * 1.85f)
    val bobY = -0.18f + 0.07f * sin(t * 1.85f - 0.8f)
    val rotY = sin(t * 0.28f) * 0.26f
    if (mode == 0) {
        // Bioluminescent bell dome (u = theta, aux = lat 0..1 from apex to margin)
        val lat = aux.coerceIn(0f, 1f)
        val bellExpand = 1f + 0.13f * pulse * lat
        val scallop = 1f + 0.055f * sin(u * 12f) * lat * lat
        val r = sin(lat * PI.toFloat() * 0.54f) * 0.72f * bellExpand * scallop
        val y = bobY - cos(lat * PI.toFloat() * 0.54f) * 0.48f * (1f - 0.08f * pulse)
        project3DPoint(cos(u + t * 0.16f) * r, y, sin(u + t * 0.16f) * r, rotY, 0.26f, -0.08f, out)
    } else {
        // Flowing trailing tentacles (mode 1..10, u = length 0..1)
        val idx = mode - 1
        val anchorAngle = (idx.toFloat() / 10f) * 2f * PI.toFloat() + t * 0.16f
        val anchorR = (if (idx % 2 == 0) 0.44f else 0.28f) * (1f + 0.10f * pulse)
        val sway = sin(u * 5.2f - t * 2.4f + idx * 0.85f) * (0.06f + 0.22f * u)
        val driftZ = cos(u * 4.1f - t * 2.0f + idx * 1.1f) * (0.05f + 0.16f * u)
        val x = cos(anchorAngle) * anchorR * (1f - 0.35f * u) + sway
        val z = sin(anchorAngle) * anchorR * (1f - 0.35f * u) + driftZ
        val y = bobY + 0.04f + u * (0.98f + 0.12f * aux)
        project3DPoint(x, y, z, rotY, 0.22f, -0.08f, out)
    }
}

private fun projectDysonRingPoint(ring: Int, u: Float, t: Float, out: FloatArray) {
    val rad = if (ring == 0) 1.04f else 1.12f
    val a = u + t * (if (ring == 0) 0.58f else -0.44f)
    val x = cos(a) * rad
    val y = sin(a) * rad
    if (ring == 0) {
        project3DPoint(x, y, 0f, t * 0.28f, 1.05f, 0.38f, out)
    } else {
        project3DPoint(x, y, 0f, -t * 0.22f, 0.92f, -0.56f, out)
    }
}

private fun projectGalaxyPoint(mode: Int, u: Float, aux: Float, t: Float, out: FloatArray) {
    val rotX = 1.04f + sin(t * 0.24f) * 0.08f
    val rotZ = -0.26f
    when (mode) {
        // 0..3: Four logarithmic spiral arms of primary galaxy
        in 0..3 -> {
            val r = (0.08f + u * 0.94f)
            val armOffset = mode * (PI.toFloat() * 0.5f)
            val spin = armOffset + u * 3.85f - t * (0.52f + 0.35f / (r + 0.25f))
            val spread = aux * 0.16f * (0.4f + u)
            val x = cos(spin) * r + cos(spin + 1.57f) * spread
            val z = sin(spin) * r + sin(spin + 1.57f) * spread
            val y = exp(-r * 3.2f) * aux * 0.24f
            project3DPoint(x, y, z, sin(t * 0.18f) * 0.22f, rotX, rotZ, out)
        }
        // 4: Orbiting companion dwarf galaxy & tidal star bridge
        else -> {
            val compAngle = t * 0.28f + 0.6f
            val cx = cos(compAngle) * 0.86f
            val cz = sin(compAngle) * 0.86f
            val cy = -0.18f
            val s = u.coerceIn(0f, 1f)
            // Quadratic Bezier tidal arc from primary core (0,0,0) to companion (cx, cy, cz)
            val midX = cx * 0.45f - cz * 0.35f
            val midZ = cz * 0.45f + cx * 0.35f
            val midY = -0.32f
            val inv = 1f - s
            val bx = 2f * inv * s * midX + s * s * cx
            val by = 2f * inv * s * midY + s * s * cy
            val bz = 2f * inv * s * midZ + s * s * cz
            project3DPoint(bx + aux * 0.05f, by, bz + aux * 0.05f, sin(t * 0.18f) * 0.22f, rotX, rotZ, out)
        }
    }
}

private fun projectAstrolabePoint(ring: Int, u: Float, aux: Float, t: Float, out: FloatArray) {
    val tiltX = 0.46f + sin(t * 0.25f) * 0.10f
    val tiltY = sin(t * 0.20f) * 0.22f
    when (ring) {
        0 -> {
            // Outer engraved degree ring
            val a = u + t * 0.14f
            project3DPoint(cos(a) * 1.02f, sin(a) * 1.02f, 0f, tiltY, tiltX, 0f, out)
        }
        1 -> {
            // Off-center ecliptic zodiac ring
            val a = u - t * 0.24f
            val x = cos(a) * 0.70f + 0.14f * cos(t * 0.3f)
            val y = sin(a) * 0.70f + 0.14f * sin(t * 0.3f)
            project3DPoint(x, y, 0.08f * sin(a), tiltY, tiltX, 0.15f, out)
        }
        else -> {
            // Planetary orbits (ring 2..5)
            val pIdx = (ring - 2).coerceIn(0, 3)
            val r = 0.34f + pIdx * 0.18f
            val speed = (1.15f - pIdx * 0.22f) * (if (pIdx % 2 == 0) 1f else -1f)
            val a = u + t * speed
            project3DPoint(cos(a) * r, sin(a) * r, sin(a + pIdx) * 0.10f * aux, tiltY, tiltX, pIdx * 0.18f, out)
        }
    }
}

private fun projectChladniPoint(u: Float, v: Float, t: Float, out: FloatArray) {
    // Smoothly morph harmonic mode pairs (3,5) -> (4,7) -> (5,2)
    val cycle = (t * 0.22f) % 3f
    val phase = cycle - cycle.toInt()
    val blend = phase * phase * (3f - 2f * phase)
    val n0: Float; val m0: Float; val n1: Float; val m1: Float
    when (cycle.toInt()) {
        0 -> { n0 = 3f; m0 = 5f; n1 = 4f; m1 = 7f }
        1 -> { n0 = 4f; m0 = 7f; n1 = 5f; m1 = 2f }
        else -> { n0 = 5f; m0 = 2f; n1 = 3f; m1 = 5f }
    }
    val pi = PI.toFloat()
    val w0 = cos(n0 * pi * u * 0.5f) * cos(m0 * pi * v * 0.5f) - cos(m0 * pi * u * 0.5f) * cos(n0 * pi * v * 0.5f)
    val w1 = cos(n1 * pi * u * 0.5f) * cos(m1 * pi * v * 0.5f) - cos(m1 * pi * u * 0.5f) * cos(n1 * pi * v * 0.5f)
    val wave = (w0 + (w1 - w0) * blend) * cos(t * 1.4f)
    val radial = sqrt(u * u + v * v).coerceAtMost(1.25f)
    val mask = (1.05f - 0.45f * radial * radial).coerceAtLeast(0.15f)
    val y = -wave * 0.24f * mask
    project3DPoint(u * 0.96f, y, v * 0.96f, t * 0.20f, 0.72f + sin(t * 0.25f) * 0.08f, 0f, out)
}

internal fun DrawScope.drawExtendedStageBackdrop(
    kind: NexoParticleStageKind,
    sim: NexoParticleSimulation,
    palette: StagePalette,
    centerX: Float,
    centerY: Float,
    radius: Float,
    t: Float,
    dark: Boolean,
) {
    val p = sim.proj
    val pB = sim.projB
    when (kind) {
        NexoParticleStageKind.CELESTIAL_LOTUS_CAUSTICS -> {
            // Radiant caustic core bloom
            val coreScale = (radius * 0.55f / 100f).coerceAtLeast(1e-3f)
            withTransform({
                translate(left = centerX, top = centerY - radius * 0.06f)
                scale(scaleX = coreScale, scaleY = coreScale, pivot = Offset.Zero)
            }) {
                drawCircle(brush = palette.solarCoreBrush, radius = 100f, center = Offset.Zero)
            }
            val rimStroke = Stroke(width = 1.1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            for (tier in 2 downTo 0) {
                val petals = when (tier) { 0 -> 6; 1 -> 10; else -> 14 }
                val tierTint = when (tier) { 0 -> palette.accentC; 1 -> palette.accentB; else -> palette.accentA }
                val path = sim.scratchPath
                path.rewind()
                val steps = petals * 10
                for (s in 0..steps) {
                    val theta = (s.toFloat() / steps) * 2f * PI.toFloat()
                    projectLotusPetalPoint(tier, theta, radial = 1f, t = t, out = p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                drawPath(path, tierTint.copy(alpha = if (dark) 0.11f else 0.08f))
                drawPath(path, lerp(tierTint, palette.rimInk, 0.30f).copy(alpha = if (dark) 0.36f else 0.28f), style = rimStroke)
            }
        }
        NexoParticleStageKind.KLEIN_TORUS_VORTEX -> {
            val fibers = 16
            val steps = 54
            for (f in 0 until fibers) {
                val phi = (f.toFloat() / fibers) * 2f * PI.toFloat()
                val eta = 0.42f + 0.36f * sin(phi * 2f + t * 0.45f)
                val path = sim.scratchPath
                path.rewind()
                var zAcc = 0f
                for (s in 0..steps) {
                    val u = (s.toFloat() / steps) * 2f * PI.toFloat()
                    projectHopfTorusPoint(u, phi, eta, t, p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    zAcc += p[2]
                    if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                val mix = f.toFloat() / fibers
                val tint = if (mix < 0.5f) lerp(palette.accentA, palette.accentB, mix * 2f)
                else lerp(palette.accentB, palette.accentC, (mix - 0.5f) * 2f)
                val depth = ((zAcc / (steps + 1)) + 1f) * 0.5f
                val alpha = ((if (dark) 0.14f else 0.11f) + 0.22f * depth).coerceIn(0.06f, 0.40f)
                drawPath(path, tint.copy(alpha = alpha), style = Stroke(width = (0.85f + 0.75f * depth).dp.toPx(), cap = StrokeCap.Round))
            }
        }
        NexoParticleStageKind.SUPERNOVA_PULSAR_JET -> {
            // Dipole magnetic field loops
            val loopStroke = Stroke(width = 1.05.dp.toPx(), cap = StrokeCap.Round)
            for (loop in 1..6) {
                val path = sim.scratchPath
                path.rewind()
                val steps = 42
                for (s in 0..steps) {
                    val theta = 0.16f + (s.toFloat() / steps) * (PI.toFloat() - 0.32f)
                    projectPulsarPoint(loop, theta, 0f, t, p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                val tint = if (loop % 2 == 0) palette.accentA else palette.accentB
                drawPath(path, tint.copy(alpha = if (dark) 0.24f else 0.18f), style = loopStroke)
            }
            // Twin polar relativistic jets
            val jetStroke = Stroke(width = 1.45.dp.toPx(), cap = StrokeCap.Round)
            for (dir in intArrayOf(-1, 1)) {
                val path = sim.scratchPath
                path.rewind()
                val steps = 36
                for (s in 0..steps) {
                    val h = 0.08f + (s.toFloat() / steps) * 0.96f
                    projectPulsarPoint(0, h, dir.toFloat(), t, p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, palette.accentC.copy(alpha = if (dark) 0.38f else 0.30f), style = jetStroke)
            }
            // Blazing neutron star core
            val coreScale = (radius * 0.34f / 100f).coerceAtLeast(1e-3f)
            withTransform({
                translate(left = centerX, top = centerY)
                scale(scaleX = coreScale, scaleY = coreScale, pivot = Offset.Zero)
            }) {
                drawCircle(brush = palette.solarCoreBrush, radius = 100f, center = Offset.Zero)
            }
            drawCircle(palette.streamAccent.copy(alpha = if (dark) 0.72f else 0.56f), radius * 0.095f, Offset(centerX, centerY))
        }
        NexoParticleStageKind.BIOLUM_JELLYFISH_NEBULA -> {
            // Translucent bell rim & 12 ribbed bioluminescent canals
            val path = sim.scratchPath
            path.rewind()
            val rimSteps = 64
            for (s in 0..rimSteps) {
                val u = (s.toFloat() / rimSteps) * 2f * PI.toFloat()
                projectJellyfishPoint(0, u, 1f, t, p)
                val x = centerX + p[0] * radius
                val y = centerY + p[1] * radius
                if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            drawPath(path, palette.accentA.copy(alpha = if (dark) 0.12f else 0.09f))
            drawPath(path, palette.accentA.copy(alpha = if (dark) 0.38f else 0.30f), style = Stroke(width = 1.3.dp.toPx()))
            val ribStroke = Stroke(width = 0.95.dp.toPx(), cap = StrokeCap.Round)
            for (rib in 0 until 12) {
                val theta = (rib.toFloat() / 12f) * 2f * PI.toFloat()
                path.rewind()
                for (k in 0..16) {
                    projectJellyfishPoint(0, theta, k / 16f, t, p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                val ribTint = if (rib % 2 == 0) palette.accentA else palette.accentB
                drawPath(path, ribTint.copy(alpha = if (dark) 0.24f else 0.18f), style = ribStroke)
            }
            // Flowing trailing tentacles
            val tentStroke = Stroke(width = 1.0.dp.toPx(), cap = StrokeCap.Round)
            for (m in 1..10) {
                path.rewind()
                for (k in 0..22) {
                    projectJellyfishPoint(m, k / 22f, (m % 3) * 0.25f, t, p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                val tint = when (m % 3) { 0 -> palette.accentA; 1 -> palette.accentB; else -> palette.accentC }
                drawPath(path, tint.copy(alpha = if (dark) 0.26f else 0.20f), style = tentStroke)
            }
        }
        NexoParticleStageKind.ICOSAHEDRAL_DYSON_SWARM -> {
            // Blazing solar core inside geodesic cage
            val coreScale = (radius * 0.48f / 100f).coerceAtLeast(1e-3f)
            withTransform({
                translate(left = centerX, top = centerY)
                scale(scaleX = coreScale, scaleY = coreScale, pivot = Offset.Zero)
            }) {
                drawCircle(brush = palette.solarCoreBrush, radius = 100f, center = Offset.Zero)
            }
            // Two counter-rotating Dyson collector rings
            val ringStroke = Stroke(width = 1.15.dp.toPx(), cap = StrokeCap.Round)
            for (rIdx in 0..1) {
                val path = sim.scratchPath
                path.rewind()
                for (s in 0..56) {
                    projectDysonRingPoint(rIdx, (s.toFloat() / 56f) * 2f * PI.toFloat(), t, p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                drawPath(path, (if (rIdx == 0) palette.accentA else palette.accentB).copy(alpha = if (dark) 0.26f else 0.20f), style = ringStroke)
            }
            // Geodesic icosahedron vertices & translucent glass facets
            val vx = sim.tesseractScreenX
            val vy = sim.tesseractScreenY
            val vz = sim.tesseractDepth
            for (v in 0 until 12) {
                projectIcoVertex(v, t, p)
                vx[v] = centerX + p[0] * radius
                vy[v] = centerY + p[1] * radius
                vz[v] = p[2]
            }
            val faceStroke = Stroke(width = 0.95.dp.toPx(), join = StrokeJoin.Round)
            for (f in 0 until ICO_FACES.size step 3) {
                val a = ICO_FACES[f]; val b = ICO_FACES[f + 1]; val c = ICO_FACES[f + 2]
                val zAvg = (vz[a] + vz[b] + vz[c]) / 3f
                val path = sim.scratchPath
                path.rewind()
                path.moveTo(vx[a], vy[a]); path.lineTo(vx[b], vy[b]); path.lineTo(vx[c], vy[c]); path.close()
                val tint = when ((f / 3) % 3) { 0 -> palette.accentA; 1 -> palette.accentB; else -> palette.accentC }
                val alpha = ((if (dark) 0.055f else 0.04f) + (zAvg + 1f) * 0.045f).coerceIn(0.02f, 0.16f)
                drawPath(path, tint.copy(alpha = alpha))
                drawPath(path, lerp(tint, palette.rimInk, 0.35f).copy(alpha = (alpha * 2.4f).coerceAtMost(0.42f)), style = faceStroke)
            }
        }
        NexoParticleStageKind.GALACTIC_SPIRAL_COLLISION -> {
            // Radiant galactic core bulge
            val bulgeScale = (radius * 0.44f / 100f).coerceAtLeast(1e-3f)
            withTransform({
                translate(left = centerX, top = centerY)
                scale(scaleX = bulgeScale, scaleY = bulgeScale * 0.72f, pivot = Offset.Zero)
            }) {
                drawCircle(brush = palette.solarCoreBrush, radius = 100f, center = Offset.Zero)
            }
            // 4 logarithmic spiral arm ribbons
            val armStroke = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round)
            for (arm in 0 until 4) {
                val path = sim.scratchPath
                path.rewind()
                for (s in 0..42) {
                    projectGalaxyPoint(arm, s / 42f, 0f, t, p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                val tint = if (arm % 2 == 0) palette.accentA else palette.accentB
                drawPath(path, tint.copy(alpha = if (dark) 0.24f else 0.18f), style = armStroke)
            }
            // Arching tidal bridge & companion galaxy halo
            val bridge = sim.scratchPath
            bridge.rewind()
            for (s in 0..32) {
                projectGalaxyPoint(4, s / 32f, 0f, t, p)
                val x = centerX + p[0] * radius
                val y = centerY + p[1] * radius
                if (s == 0) bridge.moveTo(x, y) else bridge.lineTo(x, y)
            }
            drawPath(bridge, palette.accentC.copy(alpha = if (dark) 0.30f else 0.22f), style = Stroke(width = 1.15.dp.toPx(), cap = StrokeCap.Round))
            // Companion core glow at endpoint p
            val compX = centerX + p[0] * radius
            val compY = centerY + p[1] * radius
            drawCircle(palette.accentB.copy(alpha = if (dark) 0.26f else 0.20f), radius * 0.14f, Offset(compX, compY))
            drawCircle(palette.streamAccent.copy(alpha = if (dark) 0.76f else 0.62f), radius * 0.045f, Offset(compX, compY))
        }
        NexoParticleStageKind.CHRONO_ASTROLABE_ORRERY -> {
            // Central sun & astrolabe degree rings
            val sunScale = (radius * 0.32f / 100f).coerceAtLeast(1e-3f)
            withTransform({
                translate(left = centerX, top = centerY)
                scale(scaleX = sunScale, scaleY = sunScale, pivot = Offset.Zero)
            }) {
                drawCircle(brush = palette.solarCoreBrush, radius = 100f, center = Offset.Zero)
            }
            val thinStroke = Stroke(width = 0.95.dp.toPx())
            for (ring in 0..5) {
                val path = sim.scratchPath
                path.rewind()
                val steps = 64
                for (s in 0..steps) {
                    projectAstrolabePoint(ring, (s.toFloat() / steps) * 2f * PI.toFloat(), 1f, t, p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                val tint = when (ring) { 0 -> palette.accentA; 1 -> palette.accentB; else -> palette.accentC }
                val alpha = if (ring <= 1) (if (dark) 0.30f else 0.24f) else (if (dark) 0.14f else 0.11f)
                drawPath(path, tint.copy(alpha = alpha), style = thinStroke)
            }
            // Precision degree ticks on outer ring + rotating alidade rule
            val tickStroke = 0.85.dp.toPx()
            for (tk in 0 until 36) {
                val ang = (tk.toFloat() / 36f) * 2f * PI.toFloat()
                projectAstrolabePoint(0, ang, 1f, t, p)
                val innerFactor = if (tk % 3 == 0) 0.89f else 0.94f
                val ox = centerX + p[0] * radius
                val oy = centerY + p[1] * radius
                val ix = centerX + p[0] * radius * innerFactor
                val iy = centerY + p[1] * radius * innerFactor
                drawLine(palette.accentA.copy(alpha = if (dark) 0.34f else 0.26f), Offset(ix, iy), Offset(ox, oy), tickStroke, StrokeCap.Round)
            }
            // Alidade rotating sight bar
            val aliAng = t * 0.42f
            projectAstrolabePoint(0, aliAng, 1f, t, p)
            projectAstrolabePoint(0, aliAng + PI.toFloat(), 1f, t, pB)
            drawLine(
                palette.streamAccent.copy(alpha = if (dark) 0.36f else 0.28f),
                Offset(centerX + p[0] * radius, centerY + p[1] * radius),
                Offset(centerX + pB[0] * radius, centerY + pB[1] * radius),
                1.1.dp.toPx(),
                StrokeCap.Round,
            )
            // 4 glowing orbiting planets
            for (pl in 0 until 4) {
                projectAstrolabePoint(2 + pl, pl * 1.6f, 1f, t, p)
                val px = centerX + p[0] * radius
                val py = centerY + p[1] * radius
                val pTint = when (pl % 3) { 0 -> palette.accentA; 1 -> palette.accentB; else -> palette.accentC }
                val pr = (3.0f + (pl % 2) * 1.1f).dp.toPx()
                drawCircle(pTint.copy(alpha = 0.26f), pr * 2.2f, Offset(px, py))
                drawCircle(pTint.copy(alpha = 0.92f), pr, Offset(px, py))
            }
        }
        NexoParticleStageKind.CYMATIC_CHLADNI_RESONANCE -> {
            val lines = 9
            val segs = 38
            val stroke = Stroke(width = 0.9.dp.toPx(), cap = StrokeCap.Round)
            for (row in 0 until lines) {
                val v = (row.toFloat() / (lines - 1)) * 1.76f - 0.88f
                val path = sim.scratchPath
                path.rewind()
                for (c in 0..segs) {
                    val u = (c.toFloat() / segs) * 1.76f - 0.88f
                    projectChladniPoint(u, v, t, p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (c == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                val mix = row.toFloat() / (lines - 1)
                val tint = if (mix < 0.5f) lerp(palette.accentA, palette.accentB, mix * 2f) else lerp(palette.accentB, palette.accentC, (mix - 0.5f) * 2f)
                drawPath(path, tint.copy(alpha = if (dark) 0.24f else 0.18f), style = stroke)
            }
            for (col in 0 until lines) {
                val u = (col.toFloat() / (lines - 1)) * 1.76f - 0.88f
                val path = sim.scratchPath
                path.rewind()
                for (r in 0..segs) {
                    val v = (r.toFloat() / segs) * 1.76f - 0.88f
                    projectChladniPoint(u, v, t, p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (r == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                val mix = col.toFloat() / (lines - 1)
                val tint = if (mix < 0.5f) lerp(palette.accentC, palette.accentA, mix * 2f) else lerp(palette.accentA, palette.accentB, (mix - 0.5f) * 2f)
                drawPath(path, tint.copy(alpha = if (dark) 0.20f else 0.15f), style = stroke)
            }
        }
        else -> Unit
    }
}

internal fun sampleExtendedStageStreamPoint(
    kind: NexoParticleStageKind,
    i: Int,
    progress: Float,
    lane: Float,
    t: Float,
    centerX: Float,
    centerY: Float,
    radius: Float,
    p: FloatArray,
    pB: FloatArray,
): Offset {
    when (kind) {
        NexoParticleStageKind.CELESTIAL_LOTUS_CAUSTICS ->
            projectLotusPetalPoint(i % 3, progress * 2f * PI.toFloat(), 0.35f + 0.65f * progress, t, p)
        NexoParticleStageKind.KLEIN_TORUS_VORTEX ->
            projectHopfTorusPoint(progress * 2f * PI.toFloat(), (i % 12) * (PI.toFloat() / 6f), 0.58f + lane * 0.18f, t, p)
        NexoParticleStageKind.SUPERNOVA_PULSAR_JET -> {
            val mode = if (i % 3 == 0) 0 else (i % 6) + 1
            val u = if (mode == 0) 0.10f + progress * 0.94f else 0.18f + progress * (PI.toFloat() - 0.36f)
            projectPulsarPoint(mode, u, if (i % 2 == 0) 1f else -1f, t, p)
        }
        NexoParticleStageKind.BIOLUM_JELLYFISH_NEBULA ->
            projectJellyfishPoint((i % 10) + 1, progress, lane * 0.4f, t, p)
        NexoParticleStageKind.ICOSAHEDRAL_DYSON_SWARM -> {
            if (i % 3 == 0) {
                projectDysonRingPoint(i % 2, progress * 2f * PI.toFloat(), t, p)
            } else {
                val e = (i % (ICO_EDGES.size / 2)) * 2
                projectIcoVertex(ICO_EDGES[e], t, p)
                projectIcoVertex(ICO_EDGES[e + 1], t, pB)
                p[0] += (pB[0] - p[0]) * progress
                p[1] += (pB[1] - p[1]) * progress
            }
        }
        NexoParticleStageKind.GALACTIC_SPIRAL_COLLISION ->
            projectGalaxyPoint(if (i % 5 == 0) 4 else i % 4, progress, lane * 0.25f, t, p)
        NexoParticleStageKind.CHRONO_ASTROLABE_ORRERY ->
            projectAstrolabePoint((i % 6), progress * 2f * PI.toFloat(), 1f, t, p)
        NexoParticleStageKind.CYMATIC_CHLADNI_RESONANCE -> {
            val ang = (i.toFloat() / 36f) * 2f * PI.toFloat() + t * 0.25f
            val r = 0.15f + progress * 0.80f
            projectChladniPoint(cos(ang) * r, sin(ang) * r, t, p)
        }
        else -> {
            p[0] = 0f; p[1] = 0f
        }
    }
    return Offset(centerX + p[0] * radius, centerY + p[1] * radius)
}
