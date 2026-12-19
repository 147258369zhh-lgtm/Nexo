package io.github.mangi.nexo.agent.runtime

/** Verifies OEM assistant IPC callers by UID ownership and an explicitly pinned signer. */
object AgentRuntimeCallerPolicy {
    const val BREENO_PACKAGE = "com.heytap.speechassist"
    const val XIAOAI_PACKAGE = "com.miui.voiceassist"
    internal const val BREENO_SIGNER_SHA256 =
        "4b9095b0b71b655a83d52d80ab9f6ab75ae92d981ff18d41377bcba324d486ee"
    internal const val XIAOAI_SIGNER_SHA256 =
        "c9009d01ebf9f5d0302bc71b2fe9aa9a47a432bba17308a3111b75d7b2149025"

    private val allowedSignerSha256 = mapOf(
        BREENO_PACKAGE to setOf(BREENO_SIGNER_SHA256),
        XIAOAI_PACKAGE to setOf(XIAOAI_SIGNER_SHA256),
    )

    fun isNexoUid(callingUid: Int, nexoUid: Int): Boolean =
        callingUid >= 0 && callingUid == nexoUid

    /** Null source is reserved for an already-authenticated in-app caller. */
    fun mayStartRun(externalSource: String?, requestedSource: String?, operation: String): Boolean =
        externalSource == null ||
            (requestedSource == externalSource && operation == AgentRuntimeWire.OP_CHAT)

    /** External callers may only read, cancel, acknowledge, or attach to their own handoffs. */
    fun mayAccessRun(externalSource: String?, runSource: String?): Boolean =
        externalSource == null || externalSource == runSource

    fun externalHandoffSource(
        callingUid: Int,
        nexoUid: Int,
        packagesForUid: Array<String>?,
        hasSigningCertificate: (packageName: String, sha256: String) -> Boolean,
    ): String? {
        if (callingUid < 0 || callingUid == nexoUid) return null
        val packages = packagesForUid?.toSet().orEmpty()
        // A shared UID makes package-name attribution ambiguous. Fail closed rather than
        // granting the handoff capability to every package sharing an OEM package's UID.
        if (packages.size != 1) return null
        val caller = packages.single()
        val expectedSigners = allowedSignerSha256[caller] ?: return null
        if (expectedSigners.none { signer -> runCatching { hasSigningCertificate(caller, signer) }.getOrDefault(false) }) {
            return null
        }
        return when (caller) {
            XIAOAI_PACKAGE -> "xiaoai"
            BREENO_PACKAGE -> "breeno"
            else -> null
        }
    }

}

fun sha256FingerprintBytes(value: String): ByteArray? {
    if (value.length != 64 || value.any { it.digitToIntOrNull(16) == null }) return null
    return runCatching { value.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }.getOrNull()
}
