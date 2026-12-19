package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.MigrationCategory
import io.github.zhh_lgtm.nexo.kernel.api.NexoProduct
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SwitchPhoneBackupVerifierTest {
    @get:Rule val temp = TemporaryFolder()
    private val archive = SwitchPhoneArchive("plugin2-local-approvals")
    private val verifier = SwitchPhoneBackupVerifier(archive, Json, { emptyMap() }) {
        _, _ -> error("No credentials expected")
    }

    private fun directoryZip(data: ByteArray): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("modules/"))
            zip.write(data)
            zip.closeEntry()
        }
        return bytes.toByteArray()
    }

    @Test fun directoryEntriesCannotBypassDecompressionAccounting() {
        assertNull(verifier.extractArchive(directoryZip(byteArrayOf()).inputStream(), temp.root) {})
        assertThrows(NexoBackupException::class.java) {
            verifier.extractArchive(directoryZip(ByteArray(65_536)).inputStream(), temp.root) {}
        }
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun validHashesDoNotAuthorizeCrossModulePathsOrMissingSummaries() {
        val owner = BackupModuleId.WORKSPACE_FILES
        val path = archive.modulePayloadEntry(owner)
        val file = temp.root.resolve(path)
        file.parentFile!!.mkdirs()
        file.writeText("{}")
        val entry = SwitchPhoneEntryManifest(path, owner.wireId, file.length(), archive.sha256Hex(file),
            MigrationCategory.WORKSPACE_FILES.name)
        val summary = SwitchPhoneModuleManifest(owner.wireId, entryCount = 1, bytes = file.length(),
            sha256 = archive.moduleSha256(listOf(entry)))
        val manifest = SwitchPhoneBackupManifest(
            exportedAt = 1, appVersion = "1.0", sourceApplicationId = NexoProduct.APPLICATION_ID,
            migrationSchemaVersion = NexoProduct.DATA_SCHEMA_VERSION, encrypted = false,
            selectedModules = listOf(owner.wireId), moduleSummaries = listOf(summary),
            entries = listOf(entry), totalEntries = 1, totalBytes = file.length(),
        )
        fun verify(value: SwitchPhoneBackupManifest): SwitchPhoneBackupManifest {
            temp.root.resolve(SWITCH_MANIFEST_ENTRY).writeText(Json.encodeToString(value))
            return verifier.readAndVerifyManifest(temp.root, false, null, false)
        }
        assertEquals(manifest, verify(manifest))
        val legacy = manifest.copy(schemaVersion = 1, moduleSummaries = emptyList())
        assertEquals(legacy, verify(legacy))
        assertThrows(NexoBackupException::class.java) {
            verify(legacy.copy(entries = listOf(entry.copy(sha256 = "0".repeat(64)))))
        }
        assertThrows(NexoBackupException::class.java) { verify(manifest.copy(moduleSummaries = emptyList())) }
        val other = BackupModuleId.APP_SETTINGS.wireId
        assertThrows(NexoBackupException::class.java) {
            verify(manifest.copy(selectedModules = listOf(other), entries = listOf(entry.copy(moduleId = other)),
                moduleSummaries = listOf(summary.copy(moduleId = other))))
        }
    }

    @Test fun stagingKeyIsScopedToTheWrapperAndCiphertextIsAuthenticated() {
        val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        val wrapper = RestoreSecretsKeystoreWrapper { key }
        val file = temp.root.resolve("secrets.enc")
        val plain = "my local test key".encodeToByteArray()
        wrapper.wrapToFile(plain, file)
        assertArrayEquals(plain, wrapper.unwrapFromFile(file))
        val wrong = RestoreSecretsKeystoreWrapper { SecretKeySpec(ByteArray(32) { 9 }, "AES") }
        assertThrows(NexoBackupException::class.java) { wrong.unwrapFromFile(file) }
        file.writeBytes(file.readBytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })
        assertThrows(NexoBackupException::class.java) { wrapper.unwrapFromFile(file) }
    }
}
