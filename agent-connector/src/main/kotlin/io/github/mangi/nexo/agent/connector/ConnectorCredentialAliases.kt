package io.github.mangi.nexo.agent.connector

import io.github.zhh_lgtm.nexo.kernel.api.AliasCredentialStore

/** Fixed aliases for credentials stored by earlier and current Nexo installations. */
class ConnectorCredentialAliases private constructor(
    private val current: String,
    private val retired: String,
) {
    // Read the retired value only if the current slot is absent. A corrupt current value is an
    // error, not permission to revive an older login. Reading does not mutate either slot.
    fun load(store: AliasCredentialStore): String? = store.load(current) ?: store.load(retired)

    fun save(store: AliasCredentialStore, secret: String) {
        store.saveReplacing(current, secret, retired)
    }

    fun delete(store: AliasCredentialStore) {
        store.deleteAliases(current, retired)
    }

    companion object {
        fun mail(preset: MailPreset) = ConnectorCredentialAliases("nexo-mail.${preset.id}", "eta-mail.${preset.id}")

        fun drive(provider: CloudDriveProvider) = when (provider) {
            CloudDriveProvider.DRIVE_115 -> ConnectorCredentialAliases("nexo-drive.115", "eta-drive.115")
            CloudDriveProvider.DRIVE_123 -> ConnectorCredentialAliases("nexo-drive.123", "eta-drive.123")
        }
    }
}
