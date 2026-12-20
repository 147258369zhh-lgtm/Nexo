package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.agent.connector.CloudDriveProvider
import io.github.mangi.nexo.agent.connector.MailLogin
import io.github.mangi.nexo.agent.connector.MailPreset
import io.github.zhh_lgtm.nexo.kernel.api.AliasCredentialStore
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class ConnectorCredentialTransferTest {
    private val values = mutableMapOf<String, String>()
    private val warnings = mutableListOf<String>()
    private val storage = object : AliasCredentialStore {
        override fun load(alias: String?): String? = when (alias) {
            "nexo-mail.bad" -> error("private message")
            "nexo-mail.stop" -> throw CancellationException()
            else -> values[alias]
        }

        override fun saveReplacing(alias: String, secret: String, retiredAlias: String?): String {
            values[alias] = secret
            retiredAlias?.let(values::remove)
            return alias
        }

        override fun deleteAliases(vararg aliases: String) = error("unexpected delete")
        override fun encryptedSnapshot(alias: String): String? = error("unexpected snapshot")
        override fun restoreEncryptedSnapshot(alias: String, value: String?) = error("unexpected restore")
    }
    private val transfer = ConnectorCredentialTransfer(
        storage = storage,
        mailPresets = { listOf(MailPreset("preset", "example", "imap", "smtp", 465, MailLogin.CODE)) },
        presetIdPattern = Regex("[a-z0-9][a-z0-9._-]{0,47}"),
        providerCode = { it.name },
        parseProvider = { code -> CloudDriveProvider.entries.find { it.name == code } },
        warn = { warnings.add(it) },
    )

    @Test fun readsCurrentThenLegacyAndNeverRevivesCorruptOrBlankCurrent() {
        values.putAll(mapOf(
            "eta-mail.preset" to "first", "eta-mail.custom" to "legacy",
            "nexo-mail.current" to "new", "eta-mail.current" to "old", "eta-mail.bad" to "obsolete",
            "nexo-mail.blank" to " ", "eta-mail.blank" to "old", "eta-mail.!" to "invalid",
        ))
        val before = values.toMap()
        assertEquals(
            mapOf("preset" to "first", "custom" to "legacy", "current" to "new"),
            transfer.captureMail { values.keys },
        )
        assertEquals(before, values)
        assertFalse(warnings.single().contains("private message"))
    }

    @Test fun restoreReplacesOldSlotsAndSkipsUnknownAndBlankEntries() {
        values["eta-drive.115"] = "drive"
        values["eta-mail.other"] = "old"
        assertEquals(mapOf("DRIVE_115" to "drive"), transfer.captureDrives())
        transfer.restoreDrives(mapOf("DRIVE_115" to "new", "DRIVE_123" to " ", "unknown" to "other"))
        transfer.restoreMail(mapOf("preset" to "fixed", "other" to "custom", "!" to "no", "blank" to " "))
        assertEquals(
            mapOf("nexo-drive.115" to "new", "nexo-mail.preset" to "fixed", "nexo-mail.other" to "custom"),
            values,
        )
    }

    @Test fun capturePreservesCancellation() {
        assertThrows(CancellationException::class.java) { transfer.captureMail { setOf("eta-mail.stop") } }
    }
}
