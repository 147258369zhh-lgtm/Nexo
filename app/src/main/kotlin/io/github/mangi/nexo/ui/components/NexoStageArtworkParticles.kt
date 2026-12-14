package io.github.mangi.nexo.ui.components

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal fun populateExtendedStageParticles(
    kind: NexoParticleStageKind,
    nextRand: () -> Float,
    addParticle: (
        nx: Float,
        ny: Float,
        nz: Float,
        u: Float,
        v: Float,
        colorW: Float,
        size: Float,
        phase: Float,
        tier: Byte,
    ) -> Unit,
) {
    when (kind) {
        NexoParticleStageKind.CELESTIAL_LOTUS_CAUSTICS -> {
            for (tier in 0..2) {
                val count = 88 + tier * 36
                for (k in 0 until count) {
                    val theta = (k.toFloat() / count) * 2f * PI.toFloat()
                    val isEdge = k % 2 == 0
                    val radial = if (isEdge) 0.96f else 0.25f + nextRand() * 0.70f
                    addParticle(
                        cos(theta) * radial, sin(theta) * radial, radial,
                        theta, tier.toFloat(),
                        (tier / 2f * 0.65f + radial * 0.35f).coerceIn(0f, 1f),
                        if (isEdge) 1.55f + nextRand() * 0.72f else 1.05f + nextRand() * 0.68f,
                        theta + tier * 1.1f,
                        if (isEdge) TIER_RIM else TIER_INTERIOR,
                    )
                }
            }
        }
        NexoParticleStageKind.KLEIN_TORUS_VORTEX -> {
            val fibers = 16
            val perFiber = 24
            for (f in 0 until fibers) {
                val phi = (f.toFloat() / fibers) * 2f * PI.toFloat()
                val eta = 0.42f + 0.36f * sin(phi * 2f)
                for (k in 0 until perFiber) {
                    val s = (k.toFloat() / perFiber) * 2f * PI.toFloat()
                    val isRim = k % 2 == 0
                    addParticle(
                        cos(s), sin(s), eta,
                        s, phi,
                        (f.toFloat() / fibers),
                        if (isRim) 1.55f + nextRand() * 0.75f else 1.05f + nextRand() * 0.70f,
                        s + phi,
                        if (isRim) TIER_RIM else TIER_INTERIOR,
                    )
                }
            }
        }
        NexoParticleStageKind.SUPERNOVA_PULSAR_JET -> {
            for (k in 0 until 110) {
                val u = 0.08f + nextRand() * 0.95f
                val sign = if (k % 2 == 0) 1f else -1f
                addParticle(
                    0f, -sign * u, sign * (0.2f + nextRand() * 0.8f),
                    u, 0f,
                    (1f - u * 0.5f).coerceIn(0f, 1f),
                    1.35f + nextRand() * 0.82f,
                    u * 5f + nextRand() * 3f,
                    TIER_RIM,
                )
            }
            for (loop in 1..6) {
                for (k in 0 until 28) {
                    val theta = 0.16f + (k.toFloat() / 27f) * (PI.toFloat() - 0.32f)
                    addParticle(
                        cos(theta), sin(theta), 0f,
                        theta, loop.toFloat(),
                        loop / 6f,
                        1.15f + nextRand() * 0.72f,
                        theta + loop,
                        if (k % 3 == 0) TIER_RIM else TIER_INTERIOR,
                    )
                }
            }
            for (k in 0 until 110) {
                val u = nextRand() * 2f * PI.toFloat()
                val aux = nextRand()
                addParticle(
                    cos(u), sin(u), aux,
                    u, 7f,
                    aux,
                    1.05f + nextRand() * 0.68f,
                    u,
                    TIER_INTERIOR,
                )
            }
        }
        NexoParticleStageKind.BIOLUM_JELLYFISH_NEBULA -> {
            for (k in 0 until 210) {
                val theta = nextRand() * 2f * PI.toFloat()
                val lat = sqrt(nextRand())
                val isRim = lat > 0.82f
                addParticle(
                    cos(theta) * lat, sin(theta) * lat, lat,
                    theta, 0f,
                    lat * 0.7f,
                    if (isRim) 1.60f + nextRand() * 0.75f else 1.05f + nextRand() * 0.70f,
                    theta * 2f + lat * 3f,
                    if (isRim) TIER_RIM else TIER_INTERIOR,
                )
            }
            for (m in 1..10) {
                for (k in 0 until 18) {
                    val u = (k + 0.5f) / 18f
                    addParticle(
                        0f, u, (m % 3) * 0.25f,
                        u, m.toFloat(),
                        (0.35f + u * 0.65f).coerceIn(0f, 1f),
                        if (k % 4 == 0) 1.65f + nextRand() * 0.60f else 1.05f + nextRand() * 0.55f,
                        u * 4f + m,
                        if (k % 4 == 0) TIER_RIM else TIER_INTERIOR,
                    )
                }
            }
        }
        NexoParticleStageKind.ICOSAHEDRAL_DYSON_SWARM -> {
            val edgeCount = ICO_EDGES.size / 2
            for (e in 0 until edgeCount) {
                for (k in 0 until 7) {
                    val u = (k + 0.5f) / 7f
                    addParticle(
                        u * 2f - 1f, e.toFloat() / edgeCount, 0f,
                        u, e.toFloat(),
                        e.toFloat() / edgeCount,
                        if (k == 0 || k == 6) 1.80f else 1.25f + nextRand() * 0.55f,
                        e * 0.35f + k * 0.4f,
                        if (k == 0 || k == 6 || e % 2 == 0) TIER_RIM else TIER_INTERIOR,
                    )
                }
            }
            for (ring in 0..1) {
                for (k in 0 until 60) {
                    val u = (k.toFloat() / 60f) * 2f * PI.toFloat()
                    addParticle(
                        cos(u), sin(u), 0f,
                        u, -(ring + 1).toFloat(),
                        if (ring == 0) 0.18f else 0.72f,
                        1.45f + nextRand() * 0.65f,
                        u,
                        TIER_RIM,
                    )
                }
            }
            val golden = (PI * (3.0 - sqrt(5.0))).toFloat()
            for (k in 0 until 72) {
                val y = 1f - (k.toFloat() / 71f) * 2f
                val rY = sqrt((1f - y * y).coerceAtLeast(0f))
                val th = k * golden
                val r = 0.28f
                addParticle(
                    cos(th) * rY * r, y * r, sin(th) * rY * r,
                    th, 99f,
                    0.08f,
                    1.35f + nextRand() * 0.65f,
                    th,
                    TIER_RIM,
                )
            }
        }
        NexoParticleStageKind.GALACTIC_SPIRAL_COLLISION -> {
            for (arm in 0 until 4) {
                for (k in 0 until 78) {
                    val u = sqrt((k + 0.5f) / 78f)
                    val spread = nextRand() * 2f - 1f
                    addParticle(
                        u, spread, spread,
                        u, arm.toFloat(),
                        (u * 0.78f + (arm % 2) * 0.22f).coerceIn(0f, 1f),
                        if (k % 4 == 0) 1.65f + nextRand() * 0.72f else 1.05f + nextRand() * 0.68f,
                        u * 5f + arm * 1.4f,
                        if (k % 4 == 0 || u < 0.24f) TIER_RIM else TIER_INTERIOR,
                    )
                }
            }
            for (k in 0 until 64) {
                val u = (k + 0.5f) / 64f
                val spread = nextRand() * 2f - 1f
                addParticle(
                    u, spread, spread,
                    u, 4f,
                    0.85f,
                    1.45f + nextRand() * 0.70f,
                    u * 6f,
                    TIER_RIM,
                )
            }
        }
        NexoParticleStageKind.CHRONO_ASTROLABE_ORRERY -> {
            for (ring in 0..1) {
                val n = if (ring == 0) 108 else 84
                for (k in 0 until n) {
                    val u = (k.toFloat() / n) * 2f * PI.toFloat()
                    addParticle(
                        cos(u), sin(u), 1f,
                        u, ring.toFloat(),
                        if (ring == 0) 0.14f else 0.55f,
                        if (k % 3 == 0) 1.65f + nextRand() * 0.55f else 1.15f + nextRand() * 0.55f,
                        u,
                        if (k % 3 == 0) TIER_RIM else TIER_INTERIOR,
                    )
                }
            }
            for (pl in 0 until 4) {
                val n = 40 + pl * 6
                for (k in 0 until n) {
                    val u = (k.toFloat() / n) * 2f * PI.toFloat()
                    addParticle(
                        cos(u), sin(u), 1f,
                        u, (2 + pl).toFloat(),
                        (0.25f + pl * 0.22f).coerceIn(0f, 1f),
                        if (k % 5 == 0) 1.55f + nextRand() * 0.65f else 1.05f + nextRand() * 0.55f,
                        u + pl,
                        if (k % 5 == 0) TIER_RIM else TIER_INTERIOR,
                    )
                }
            }
        }
        NexoParticleStageKind.CYMATIC_CHLADNI_RESONANCE -> {
            val grid = 19
            for (r in 0 until grid) {
                val v = (r.toFloat() / (grid - 1)) * 1.76f - 0.88f
                for (c in 0 until grid) {
                    val u = (c.toFloat() / (grid - 1)) * 1.76f - 0.88f
                    val dist = sqrt(u * u + v * v)
                    if (dist > 1.08f) continue
                    val isNodal = (r + c) % 2 == 0
                    addParticle(
                        u, v, dist,
                        u, v,
                        (dist / 1.08f).coerceIn(0f, 1f),
                        if (isNodal) 1.52f + nextRand() * 0.68f else 1.05f + nextRand() * 0.62f,
                        (u + v) * 3.1f,
                        if (isNodal) TIER_RIM else TIER_INTERIOR,
                    )
                }
            }
        }
        else -> Unit
    }
}
