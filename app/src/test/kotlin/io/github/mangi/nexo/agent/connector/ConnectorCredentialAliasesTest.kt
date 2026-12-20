package io.github.mangi.nexo.agent.connector

import android.app.Application
import io.github.mangi.nexo.fork.a2a.A2ASecretStore
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ConnectorCredentialAliasesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val key = SecretKeySpec(ByteArray(32) { 37 }, "AES")
    private fun store() = A2ASecretStore(context) { key }

    @Test fun mailReadsExistingAccountsAndWritesOnlyTheCurrentAlias() = runBlocking {
        val secrets = store()
        val preset = checkNotNull(MailDirectory.find("qq_mail"))
        val mail = MailConnection(secrets)
        val legacy = JSONObject().put("email", "original@example.com").put("login", MailLogin.CODE.name)
            .put("credential", "fixture-old").toString()
        secrets.save("eta-mail.qq_mail", legacy)
        assertEquals("original@example.com", mail.account(preset)?.email)
        assertEquals(legacy, secrets.load("eta-mail.qq_mail"))
        assertNull(secrets.load("nexo-mail.qq_mail"))

        mail.save(preset, "new@example.com", MailLogin.CODE, "fixture-new")
        assertEquals("new@example.com", MailConnection(store()).account(preset)?.email)
        assertEquals("fixture-new", JSONObject(checkNotNull(secrets.load("nexo-mail.qq_mail"))).getString("credential"))
        assertNull(secrets.load("eta-mail.qq_mail"))

        secrets.save("eta-mail.qq_mail", legacy)
        mail.disconnect(preset)
        assertNull(secrets.load("nexo-mail.qq_mail"))
        assertNull(secrets.load("eta-mail.qq_mail"))
        assertNull(mail.account(preset))
    }

    @Test fun driveAliasesPreserveExistingAccountsAndRemoveOnlyTheChosenProvider() {
        val secrets = store()
        val drive115 = ConnectorCredentialAliases.drive(CloudDriveProvider.DRIVE_115)
        val drive123 = ConnectorCredentialAliases.drive(CloudDriveProvider.DRIVE_123)
        secrets.save("eta-drive.115", "original-115")
        secrets.save("eta-drive.123", "original-123")
        secrets.save("agent-unrelated", "unrelated")
        assertEquals("original-115", drive115.load(secrets))
        assertEquals("original-123", drive123.load(secrets))
        assertNull(secrets.load("nexo-drive.115"))
        assertNull(secrets.load("nexo-drive.123"))

        drive115.save(secrets, "new-115")
        drive123.save(secrets, "new-123")
        assertEquals("new-115", drive115.load(store()))
        assertEquals("new-123", drive123.load(store()))
        assertNull(secrets.load("eta-drive.115"))
        assertNull(secrets.load("eta-drive.123"))
        secrets.save("eta-drive.115", "retired-115")
        drive115.delete(secrets)
        assertNull(drive115.load(store()))
        assertEquals("new-123", drive123.load(store()))
        assertEquals("unrelated", secrets.load("agent-unrelated"))
    }

    @Test fun failedReplacementKeepsTheOldCredentialAndCorruptNewValueDoesNotFallBack() {
        val secrets = store()
        val drive = ConnectorCredentialAliases.drive(CloudDriveProvider.DRIVE_115)
        secrets.save("eta-drive.115", "original")
        val broken = A2ASecretStore(context) { error("test keystore unavailable") }
        assertThrows(IllegalStateException::class.java) { drive.save(broken, "replacement") }
        assertEquals("original", drive.load(secrets))
        assertNull(secrets.load("nexo-drive.115"))

        secrets.save("nexo-drive.115", "replacement")
        assertEquals("replacement", drive.load(secrets))
        secrets.restoreEncryptedSnapshot("nexo-drive.115", "AAAA")
        assertThrows(IllegalArgumentException::class.java) { drive.load(secrets) }
        assertNotNull(secrets.encryptedSnapshot("eta-drive.115"))
    }
}
