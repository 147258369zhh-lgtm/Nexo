package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupJsonStreams
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.NexoProduct
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SwitchPhonePayloadVerifierTest {
    @get:Rule val temp = TemporaryFolder()
    private val module = BackupModuleId.WORKSPACE_FILES
    private val manifest = SwitchPhoneBackupManifest(
        exportedAt = 1, appVersion = "1.0", sourceApplicationId = NexoProduct.APPLICATION_ID,
        migrationSchemaVersion = NexoProduct.DATA_SCHEMA_VERSION, encrypted = false, selectedModules = listOf(module.wireId),
    )

    @Test fun workspaceCannotClearOtherModulesResourcesPreferencesOrTables() {
        val payload = SwitchPhoneModulePayload(module.wireId, resourceRoots = listOf("terminal/workspace"))
        fun verify(value: SwitchPhoneModulePayload) =
            SwitchPhoneModuleLayout.payloadVerifier.verifyOwnership(temp.root, manifest, module, value)
        verify(payload)
        assertThrows(NexoBackupException::class.java) { verify(payload.copy(resourceRoots = listOf("memory"))) }
        assertThrows(NexoBackupException::class.java) {
            verify(payload.copy(prefs = listOf(LogicalPrefsSnapshot(SwitchPhoneModuleLayout.AGENT_PREFS_NAME))))
        }
        assertThrows(NexoBackupException::class.java) {
            val table = LogicalTableSnapshot(DatabaseRegistry.CORE_DB_NAME, "model_providers", emptyList(), emptyList())
            verify(payload.copy(tables = listOf(table)))
        }
        val entry = SwitchPhoneEntryManifest("resources/" + module.wireId + "/memory/x", module.wireId, 2, "a".repeat(64), "WORKSPACE_FILES")
        assertThrows(NexoBackupException::class.java) {
            SwitchPhoneModuleLayout.payloadVerifier.verifyOwnership(temp.root, manifest.copy(entries = listOf(entry)), module, payload)
        }
    }

    @Test fun malformedOrDuplicatePreferencesDoNotPassTheModulePreview() {
        val selected = BackupModuleId.MEMORY_AND_PERSONA
        val name = SwitchPhoneModuleLayout.sharedPreferencesNames(selected).single()
        val snapshot = LogicalPrefsSnapshot(name, mapOf("flag" to LogicalPrefValue("boolean", booleanValue = false)))
        fun verify(vararg preferences: LogicalPrefsSnapshot) = SwitchPhoneModuleLayout.payloadVerifier.verifyOwnership(
            temp.root, manifest.copy(selectedModules = listOf(selected.wireId)), selected,
            SwitchPhoneModulePayload(selected.wireId, prefs = preferences.toList()),
        )
        verify(snapshot)
        assertThrows(NexoBackupException::class.java) { verify(snapshot, snapshot) }
        assertThrows(NexoBackupException::class.java) {
            verify(snapshot.copy(entries = mapOf("flag" to LogicalPrefValue("boolean", intValue = 1))))
        }
    }

    @Test fun aCredentialBundleCannotOverwriteSecretsOutsideTheSelection() {
        val value = PortableSecretsBundle(selectedModules = listOf(module.wireId), plugin2Secrets = mapOf("id::field" to "fake"))
        val bytes = NexoBackupJsonStreams.json.encodeToString(value).encodeToByteArray()
        assertThrows(NexoBackupException::class.java) {
            SwitchPhoneModuleLayout.payloadVerifier.verifySecrets(bytes, setOf(module))
        }
    }
}
