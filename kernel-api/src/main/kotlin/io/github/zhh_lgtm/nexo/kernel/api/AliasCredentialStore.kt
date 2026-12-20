package io.github.zhh_lgtm.nexo.kernel.api

/** Shared credential slots. Replacement and revocation must publish all alias changes atomically. */
interface AliasCredentialStore {
    fun load(alias: String?): String?
    fun saveReplacing(alias: String, secret: String, retiredAlias: String?): String
    fun deleteAliases(vararg aliases: String)

    /** Opaque ciphertext used to roll back a configuration change without exposing a credential. */
    fun encryptedSnapshot(alias: String): String?
    fun restoreEncryptedSnapshot(alias: String, value: String?)
}
