package io.github.mangi.nexo.ui.components

import android.graphics.Path as AndroidPath
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asComposePath
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

class NexoParticleSimulation(private val model: NexoParticleFieldModel) {
    val posX = FloatArray(model.count)
    val posY = FloatArray(model.count)
    val posZ = FloatArray(model.count)
    private val homeX = FloatArray(model.count)
    private val homeY = FloatArray(model.count)
    private val velX = FloatArray(model.count)
    private val velY = FloatArray(model.count)

    // Only the time term changes each frame. Keep the angle-addition coefficients
    // with the active simulation so rotating the cached stages releases them.
    private val phaseCos = FloatArray(model.count) { cos(model.phase[it]) }
    private val phaseSin = FloatArray(model.count) { sin(model.phase[it]) }
    private val driftCos = FloatArray(model.count) { cos(model.phase[it] * 1.3f) }
    private val driftSin = FloatArray(model.count) { sin(model.phase[it] * 1.3f) }
    private fun wavePhase(i: Int) =
        model.phase[i] * 0.45f - (model.normX[i] * 0.78f + model.normY[i] * 0.62f) * 2.6f
    val waveCos = FloatArray(model.count) { cos(wavePhase(it)) }
    val waveSin = FloatArray(model.count) { sin(wavePhase(it)) }

    val scratchPath = Path()
    val proj = FloatArray(3)
    val projB = FloatArray(3)
    val tesseractScreenX = FloatArray(16)
    val tesseractScreenY = FloatArray(16)
    val tesseractDepth = FloatArray(16)

    var timeSeconds: Float = 0f
        private set
    var pulseAgeSeconds: Float = 99f
        private set
    var pulseOriginX: Float = 0f
        private set
    var pulseOriginY: Float = 0f
        private set

    private var initialized = false
    private var lastCenterX = 0f
    private var lastEmblemY = 0f
    private var lastRadius = 0f
    private var lastWordmarkY = 0f
    private var lastWordmarkHalfW = 0f
    private var lastWordmarkHalfH = 0f

    private var pointerActive = false
    private var pointerX = 0f
    private var pointerY = 0f

    private val cachedAndroidPath = AndroidPath()
    private var cachedPathCx = Float.NaN
    private var cachedPathCy = Float.NaN
    private var cachedPathR = Float.NaN
    private var cachedComposePath: Path = Path()

    fun scaledEmblemPath(cx: Float, cy: Float, radius: Float): Path {
        if (cx != cachedPathCx || cy != cachedPathCy || radius != cachedPathR) {
            cachedAndroidPath.reset()
            buildBothWingsAndroidPath(cachedAndroidPath, cx, cy, radius)
            cachedComposePath = cachedAndroidPath.asComposePath()
            cachedPathCx = cx
            cachedPathCy = cy
            cachedPathR = radius
        }
        return cachedComposePath
    }

    fun updateViewport(
        centerX: Float,
        emblemCenterY: Float,
        emblemRadius: Float,
        wordmarkCenterY: Float,
        wordmarkHalfW: Float,
        wordmarkHalfH: Float,
    ) {
        val layoutChanged = abs(centerX - lastCenterX) > 0.5f ||
            abs(emblemCenterY - lastEmblemY) > 0.5f ||
            abs(emblemRadius - lastRadius) > 0.5f
        if (!layoutChanged && initialized) return

        lastCenterX = centerX
        lastEmblemY = emblemCenterY
        lastRadius = emblemRadius
        lastWordmarkY = wordmarkCenterY
        lastWordmarkHalfW = wordmarkHalfW
        lastWordmarkHalfH = wordmarkHalfH

        recomputeHomePositions(t = timeSeconds)

        for (i in 0 until model.count) {
            if (!initialized) {
                val spread = if (model.isWordmark[i]) 1.18f else 1.34f
                val cx = centerX
                val cy = if (model.isWordmark[i]) wordmarkCenterY else emblemCenterY
                posX[i] = cx + (homeX[i] - cx) * spread + phaseCos[i] * emblemRadius * 0.14f
                posY[i] = cy + (homeY[i] - cy) * spread + phaseSin[i] * emblemRadius * 0.14f
            } else {
                posX[i] = homeX[i]
                posY[i] = homeY[i]
            }
        }
        initialized = true
    }

    private fun recomputeHomePositions(t: Float) {
        val cx = lastCenterX
        val cy = lastEmblemY
        val r = lastRadius
        val p = proj
        val pB = projB
        for (i in 0 until model.count) {
            if (model.isWordmark[i]) {
                homeX[i] = cx + model.normX[i] * lastWordmarkHalfW
                homeY[i] = lastWordmarkY + model.normY[i] * lastWordmarkHalfH
                posZ[i] = 0.25f
                continue
            }
            when (model.kind) {
                NexoParticleStageKind.NEXO_CREST -> {
                    homeX[i] = cx + model.normX[i] * r
                    homeY[i] = cy + model.normY[i] * r
                    posZ[i] = 0.2f
                    continue
                }
                NexoParticleStageKind.AURORA_MOBIUS -> projectMobiusPoint(model.paramU[i], model.paramV[i], t, p)
                NexoParticleStageKind.CELESTIAL_ARMILLARY -> {
                    val ringTag = model.paramV[i].toInt()
                    if (ringTag < 0) project3DPoint(model.normX[i], model.normY[i], model.normZ[i], t * 0.42f, 0.28f + sin(t * 0.3f) * 0.15f, 0f, p)
                    else projectArmillaryRingPoint(ringTag, model.paramU[i] + model.normZ[i] * 0.04f, t, p)
                }
                NexoParticleStageKind.BIOLUM_HELIX -> projectHelixPoint(if (model.paramV[i] >= 0f) 0 else 1, model.paramU[i], model.normZ[i], t, p)
                NexoParticleStageKind.LORENZ_BUTTERFLY -> project3DPoint(model.normX[i], model.normY[i], model.normZ[i], t * 0.38f, 0.32f + sin(t * 0.25f) * 0.14f, 0f, p)
                NexoParticleStageKind.PRISM_TESSERACT -> {
                    val edgeIdx = model.paramV[i].toInt()
                    if (edgeIdx >= 0 && edgeIdx * 2 + 1 < TESSERACT_EDGES.size) {
                        projectTesseractVertex(TESSERACT_EDGES[edgeIdx * 2], t, p)
                        projectTesseractVertex(TESSERACT_EDGES[edgeIdx * 2 + 1], t, pB)
                        val u = model.paramU[i]
                        p[0] += (pB[0] - p[0]) * u
                        p[1] += (pB[1] - p[1]) * u
                        p[2] += (pB[2] - p[2]) * u
                    } else project3DPoint(model.normX[i], model.normY[i], model.normZ[i], -t * 0.34f, t * 0.22f, 0f, p)
                }
                NexoParticleStageKind.AURORA_SILK_RIBBON -> projectSilkRibbonPoint(model.paramV[i].toInt().coerceIn(0, 4), model.paramU[i], model.normZ[i], t, p)
                NexoParticleStageKind.QUANTUM_GRAVITY_RIPPLE -> projectGravityRipplePoint(model.paramU[i], model.paramV[i], t, p)
                NexoParticleStageKind.HOLO_CRYSTAL_PRISM -> {
                    val edgeIdx = model.paramV[i].toInt()
                    if (edgeIdx >= 0 && edgeIdx * 2 + 1 < OCTA_EDGES.size) {
                        projectOctaCrystalVertex(OCTA_EDGES[edgeIdx * 2], t, p)
                        projectOctaCrystalVertex(OCTA_EDGES[edgeIdx * 2 + 1], t, pB)
                        val u = model.paramU[i]
                        p[0] += (pB[0] - p[0]) * u
                        p[1] += (pB[1] - p[1]) * u
                        p[2] += (pB[2] - p[2]) * u
                    } else project3DPoint(model.normX[i], model.normY[i], model.normZ[i], t * 0.48f, 0.35f + sin(t * 0.3f) * 0.16f, 0f, p)
                }
                NexoParticleStageKind.GARGANTUA_ACCRETION -> projectGargantuaPoint(model.paramV[i].toInt(), model.paramU[i], model.normZ[i], t, p)
                NexoParticleStageKind.CYBER_NEON_TOPOGRAPHY -> projectTopographyWavePoint(model.paramU[i], model.paramV[i], t, p)
                NexoParticleStageKind.SACRED_FIBONACCI_BLOOM -> projectFibonacciBloomPoint(model.paramU[i], model.paramV[i].toInt(), t, p)
                else -> projectExtendedStagePoint(model.kind, model, i, t, p, pB)
            }
            homeX[i] = cx + p[0] * r
            homeY[i] = cy + p[1] * r
            posZ[i] = p[2]
        }
    }

    fun settleImmediately() {
        if (!initialized) return
        recomputeHomePositions(t = timeSeconds)
        for (i in 0 until model.count) {
            posX[i] = homeX[i]
            posY[i] = homeY[i]
            velX[i] = 0f
            velY[i] = 0f
        }
    }

    fun onPointer(x: Float, y: Float, isNewPulse: Boolean) {
        pointerActive = true
        pointerX = x
        pointerY = y
        if (isNewPulse) {
            pulseOriginX = x
            pulseOriginY = y
            pulseAgeSeconds = 0f
        }
    }

    fun onPointerRelease() {
        pointerActive = false
    }

    fun step(dt: Float) {
        timeSeconds += dt
        if (pulseAgeSeconds < 10f) {
            pulseAgeSeconds += dt
        }
        if (!initialized || lastRadius <= 0f) return

        if (model.kind != NexoParticleStageKind.NEXO_CREST) {
            recomputeHomePositions(t = timeSeconds)
        }

        val stiffness = 26f
        val damping = exp(-6.8f * dt)
        val floatAmp = lastRadius * 0.017f
        val repelRadius = lastRadius * 0.76f
        val repelRadiusSq = repelRadius * repelRadius
        val repelStrength = lastRadius * 17.5f

        val cosX = cos(timeSeconds * 1.25f)
        val sinX = sin(timeSeconds * 1.25f)
        val cosY = cos(timeSeconds * 1.05f)
        val sinY = sin(timeSeconds * 1.05f)
        for (i in 0 until model.count) {
            val amplitude = if (model.isWordmark[i]) floatAmp * 0.35f else floatAmp
            val targetX = homeX[i] + (cosX * phaseCos[i] - sinX * phaseSin[i]) * amplitude
            val targetY = homeY[i] + (sinY * driftCos[i] + cosY * driftSin[i]) * amplitude

            var ax = (targetX - posX[i]) * stiffness
            var ay = (targetY - posY[i]) * stiffness

            if (pointerActive) {
                val dx = posX[i] - pointerX
                val dy = posY[i] - pointerY
                val distSq = dx * dx + dy * dy
                if (distSq > 1e-3f && distSq < repelRadiusSq) {
                    val dist = sqrt(distSq)
                    val falloff = 1f - dist / repelRadius
                    val force = repelStrength * falloff * falloff
                    val nx = dx / dist
                    val ny = dy / dist
                    val swirl = if (model.kind == NexoParticleStageKind.AURORA_MOBIUS ||
                        model.kind == NexoParticleStageKind.LORENZ_BUTTERFLY ||
                        model.kind == NexoParticleStageKind.KLEIN_TORUS_VORTEX ||
                        model.kind == NexoParticleStageKind.GALACTIC_SPIRAL_COLLISION
                    ) {
                        0.48f
                    } else {
                        0.28f
                    }
                    ax += (nx - ny * swirl) * force
                    ay += (ny + nx * swirl) * force
                }
            }

            velX[i] = (velX[i] + ax * dt) * damping
            velY[i] = (velY[i] + ay * dt) * damping
            posX[i] += velX[i] * dt
            posY[i] += velY[i] * dt
        }
    }
}

internal fun projectMobiusPoint(u: Float, v: Float, t: Float, out: FloatArray) {
    val twist = u * 0.5f + t * 0.55f
    val halfW = v * 0.85f
    val r = 0.78f + halfW * cos(twist)
    val x = r * cos(u + t * 0.22f)
    val y = r * sin(u + t * 0.22f) * 0.72f
    val z = halfW * sin(twist) + 0.28f * sin(u * 2f + t * 0.4f)
    project3DPoint(x, y, z, sin(t * 0.35f) * 0.42f, 0.52f + cos(t * 0.28f) * 0.16f, -0.24f, out)
}

internal fun projectArmillaryRingPoint(ring: Int, u: Float, t: Float, out: FloatArray) {
    val ringScale = when (ring) { 0 -> 0.82f; 1 -> 0.96f; else -> 1.08f }
    val x = cos(u) * ringScale
    val y = sin(u) * ringScale
    when (ring) {
        0 -> project3DPoint(x, y, 0f, t * 0.62f, 0.72f, t * 0.18f, out)
        1 -> project3DPoint(x, y, 0f, -t * 0.46f, -0.58f, 0.65f + t * 0.15f, out)
        else -> project3DPoint(x, y, 0f, 0.48f + sin(t * 0.4f) * 0.4f, t * 0.52f, -0.42f, out)
    }
}

internal fun projectHelixPoint(strand: Int, u: Float, radialJitter: Float, t: Float, out: FloatArray) {
    val angle = u * 2.65f * PI.toFloat() + t * 0.95f + strand * PI.toFloat()
    val radius = (0.52f + radialJitter) * (1f - 0.12f * u * u)
    project3DPoint(cos(angle) * radius, u * 0.94f, sin(angle) * radius, sin(t * 0.3f) * 0.25f, 0.22f, -0.36f, out)
}

internal fun projectTesseractVertex(index: Int, t: Float, out: FloatArray) {
    var x = if ((index and 1) != 0) 0.56f else -0.56f
    var y = if ((index and 2) != 0) 0.56f else -0.56f
    val z = if ((index and 4) != 0) 0.56f else -0.56f
    var w = if ((index and 8) != 0) 0.56f else -0.56f
    val aXW = t * 0.52f
    val c1 = cos(aXW)
    val s1 = sin(aXW)
    val nx = x * c1 - w * s1
    w = x * s1 + w * c1
    x = nx
    val aYW = t * 0.36f
    val c2 = cos(aYW)
    val s2 = sin(aYW)
    val ny = y * c2 - w * s2
    w = y * s2 + w * c2
    y = ny
    val wScale = 1.42f / (1.58f - w)
    project3DPoint(x * wScale, y * wScale, z * wScale, t * 0.32f, 0.42f, 0.24f, out)
}

internal fun projectSilkRibbonPoint(ribbon: Int, u: Float, edge: Float, t: Float, out: FloatArray) {
    val phase = ribbon * 0.72f
    val wave1 = sin(u * 2.9f + t * 1.15f + phase) * 0.32f
    val wave2 = cos(u * 1.7f - t * 0.82f + phase * 1.3f) * 0.22f
    val ribbonWidth = 0.14f * (1f - 0.38f * u * u)
    val x = u * 1.04f
    val y = (ribbon - 2) * 0.17f + wave1 + edge * ribbonWidth
    val z = wave2 + sin(u * 3.4f + t * 0.9f + edge) * 0.28f
    project3DPoint(x, y, z, sin(t * 0.32f) * 0.28f, 0.24f + cos(t * 0.26f) * 0.12f, -0.15f, out)
}

internal fun projectGravityRipplePoint(rNorm: Float, theta: Float, t: Float, out: FloatArray) {
    val envelope = 1f - 0.32f * rNorm
    val rippleZ = sin(rNorm * 10.5f - t * 3.2f) * 0.26f * envelope + cos(theta * 3f + t * 1.2f) * 0.06f * rNorm
    val x = cos(theta) * rNorm * 1.02f
    val z = sin(theta) * rNorm * 1.02f
    val y = -rippleZ + 0.12f * exp(-rNorm * 3.2f) * sin(t * 2.4f)
    project3DPoint(x, y, z, t * 0.22f, 0.68f + sin(t * 0.3f) * 0.08f, 0f, out)
}

internal fun projectOctaCrystalVertex(index: Int, t: Float, out: FloatArray) {
    val x: Float
    val y: Float
    val z: Float
    when (index) {
        0 -> { x = 0f; y = -1.02f; z = 0f }
        1 -> { x = 0f; y = 1.02f; z = 0f }
        2 -> { x = 0.82f; y = 0f; z = 0f }
        3 -> { x = -0.82f; y = 0f; z = 0f }
        4 -> { x = 0f; y = 0f; z = 0.82f }
        else -> { x = 0f; y = 0f; z = -0.82f }
    }
    project3DPoint(x, y, z, t * 0.54f, 0.34f + sin(t * 0.38f) * 0.18f, 0.18f + cos(t * 0.29f) * 0.12f, out)
}

internal fun projectGargantuaPoint(mode: Int, u: Float, radial: Float, t: Float, out: FloatArray) {
    val spin = u + t * (1.25f / radial.coerceAtLeast(0.45f))
    val rotY = sin(t * 0.25f) * 0.18f
    when (mode) {
        0 -> project3DPoint(cos(spin) * radial, sin(spin * 2f + t) * 0.03f, sin(spin) * radial, rotY, 1.18f, -0.26f, out)
        1 -> project3DPoint(cos(spin) * radial * 0.78f, -abs(sin(spin)) * radial * 0.76f - 0.08f, cos(spin) * 0.22f, rotY, 0.15f, -0.26f, out)
        else -> project3DPoint(cos(spin) * radial * 0.78f, abs(sin(spin)) * radial * 0.72f + 0.08f, -cos(spin) * 0.22f, rotY, 0.15f, -0.26f, out)
    }
}

internal fun projectTopographyWavePoint(u: Float, v: Float, t: Float, out: FloatArray) {
    val dist = hypot(u, v)
    val ridge = exp(-u * u * 2.2f) * (0.34f + 0.16f * sin(v * 3.8f - t * 1.6f))
    val harmonic = sin(u * 4.5f + t * 1.3f) * cos(v * 3.5f - t * 0.9f) * 0.14f
    val elevation = (ridge + harmonic) * (1.05f - 0.35f * dist.coerceAtMost(1.2f))
    project3DPoint(u * 1.02f, -elevation + 0.14f, v * 0.88f, sin(t * 0.24f) * 0.28f, 0.64f, 0f, out)
}

internal fun projectFibonacciBloomPoint(rNorm: Float, arm: Int, t: Float, out: FloatArray) {
    val breath = 0.88f + 0.16f * sin(t * 1.35f - rNorm * 2.4f)
    val dir = if (arm % 2 == 0) 1f else -1f
    val angle = (arm.toFloat() / 16f) * 2f * PI.toFloat() + dir * rNorm * 2.2f * PI.toFloat() + t * 0.42f * dir
    val r = (0.14f + 0.88f * rNorm) * breath
    val z = sin(rNorm * PI.toFloat() * 2f - t * 1.6f) * 0.26f * (1f - 0.4f * rNorm)
    project3DPoint(cos(angle) * r, sin(angle) * r, z, sin(t * 0.3f) * 0.24f, 0.32f + cos(t * 0.25f) * 0.14f, t * 0.12f, out)
}
