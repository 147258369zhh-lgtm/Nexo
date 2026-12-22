package io.github.mangi.nexo.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRuntimeCallerPolicyTest {
    private val ownUid = 10_001
    private val expectedBreenoSigner = "4b9095b0b71b655a83d52d80ab9f6ab75ae92d981ff18d41377bcba324d486ee"
    private val expectedXiaoAiSigner = "c9009d01ebf9f5d0302bc71b2fe9aa9a47a432bba17308a3111b75d7b2149025"

    @Test
    fun nexoUidIsInternal() {
        assertTrue(AgentRuntimeCallerPolicy.isNexoUid(ownUid, ownUid))
        assertFalse(AgentRuntimeCallerPolicy.isNexoUid(-1, ownUid))
    }

    @Test
    fun knownOemPackageAndPinnedCertificateResolveExpectedSource() {
        assertEquals("com.heytap.speechassist", AgentRuntimeCallerPolicy.BREENO_PACKAGE)
        assertEquals("com.miui.voiceassist", AgentRuntimeCallerPolicy.XIAOAI_PACKAGE)
        assertEquals(expectedBreenoSigner, AgentRuntimeCallerPolicy.BREENO_SIGNER_SHA256)
        assertEquals(expectedXiaoAiSigner, AgentRuntimeCallerPolicy.XIAOAI_SIGNER_SHA256)
        assertEquals(
            "breeno",
            resolve(AgentRuntimeCallerPolicy.BREENO_PACKAGE, 20_001) { packageName, digest ->
                packageName == AgentRuntimeCallerPolicy.BREENO_PACKAGE && digest == expectedBreenoSigner
            },
        )
        assertEquals(
            "xiaoai",
            resolve(AgentRuntimeCallerPolicy.XIAOAI_PACKAGE, 20_002) { packageName, digest ->
                packageName == AgentRuntimeCallerPolicy.XIAOAI_PACKAGE && digest == expectedXiaoAiSigner
            },
        )
    }

    @Test
    fun wrongSignerAndOrdinaryPackageFailClosed() {
        assertNull(resolve(AgentRuntimeCallerPolicy.BREENO_PACKAGE, 20_003) { _, _ -> false })
        assertNull(resolve("com.example.attacker", 20_004) { _, _ -> true })
    }

    @Test
    fun ambiguousUidUnknownUidAndNexoUidCannotClaimExternalSource() {
        assertNull(
            AgentRuntimeCallerPolicy.externalHandoffSource(
                callingUid = 20_005,
                nexoUid = ownUid,
                packagesForUid = arrayOf(AgentRuntimeCallerPolicy.XIAOAI_PACKAGE, "com.example.shared"),
            ) { _, _ -> true },
        )
        assertNull(
            AgentRuntimeCallerPolicy.externalHandoffSource(
                callingUid = -1,
                nexoUid = ownUid,
                packagesForUid = arrayOf(AgentRuntimeCallerPolicy.BREENO_PACKAGE),
            ) { _, _ -> true },
        )
        assertNull(resolve(AgentRuntimeCallerPolicy.BREENO_PACKAGE, ownUid) { _, _ -> true })
        assertNull(
            AgentRuntimeCallerPolicy.externalHandoffSource(
                callingUid = 20_006,
                nexoUid = ownUid,
                packagesForUid = null,
            ) { _, _ -> true },
        )
    }

    @Test
    fun externalCallerCanOnlyStartChatForItsOwnSource() {
        assertTrue(AgentRuntimeCallerPolicy.mayStartRun("breeno", "breeno", AgentRuntimeWire.OP_CHAT))
        assertFalse(AgentRuntimeCallerPolicy.mayStartRun("breeno", "xiaoai", AgentRuntimeWire.OP_CHAT))
        assertFalse(AgentRuntimeCallerPolicy.mayStartRun("breeno", "breeno", AgentRuntimeWire.OP_COMPACT))
        assertFalse(AgentRuntimeCallerPolicy.mayStartRun("breeno", null, AgentRuntimeWire.OP_CHAT))
        for (source in listOf("breeno", "xiaoai")) {
            val scheduled = AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE
            assertFalse(AgentRuntimeCallerPolicy.mayStartRun(source, scheduled, AgentRuntimeWire.OP_CHAT))
            assertFalse(AgentRuntimeCallerPolicy.mayAccessRun(source, scheduled))
        }
        assertTrue(AgentRuntimeCallerPolicy.mayStartRun(null, null, AgentRuntimeWire.OP_COMPACT))
    }

    @Test
    fun externalCallerCanOnlyAccessRunsWithTheSameHandoffSource() {
        assertTrue(AgentRuntimeCallerPolicy.mayAccessRun("xiaoai", "xiaoai"))
        assertFalse(AgentRuntimeCallerPolicy.mayAccessRun("xiaoai", "breeno"))
        assertFalse(AgentRuntimeCallerPolicy.mayAccessRun("xiaoai", null))
        assertTrue(AgentRuntimeCallerPolicy.mayAccessRun(null, null))
    }

    @Test
    fun signerFingerprintMustBeExactlyOneSha256Digest() {
        val bytes = requireNotNull(sha256FingerprintBytes(expectedBreenoSigner))
        assertEquals(32, bytes.size)
        assertEquals(0x4b.toByte(), bytes.first())
        assertEquals(0xee.toByte(), bytes.last())
        assertNull(sha256FingerprintBytes("abc"))
        assertNull(sha256FingerprintBytes("z" + expectedBreenoSigner.substring(1)))
    }

    private fun resolve(
        packageName: String,
        uid: Int,
        hasSigningCertificate: (packageName: String, sha256: String) -> Boolean,
    ): String? = AgentRuntimeCallerPolicy.externalHandoffSource(
        callingUid = uid,
        nexoUid = ownUid,
        packagesForUid = arrayOf(packageName),
        hasSigningCertificate = hasSigningCertificate,
    )
}
