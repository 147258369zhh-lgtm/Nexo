package io.github.mangi.nexo.agent.control

import io.github.zhh_lgtm.nexo.kernel.api.AliasCredentialStore
import android.content.Context
import io.github.mangi.nexo.agent.capability.ApiConnectorAction
import io.github.mangi.nexo.agent.capability.ApiConnectorDefinition
import io.github.mangi.nexo.agent.connector.ConnectorConfigStore
import io.github.mangi.nexo.agent.connector.SavedConnectorConfig
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ControlMutationSafetyTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val info = NexoControlCapabilityInfo(
        "settings.test", "Test", "Test", "Test", NexoControlDanger.WRITE, JSONObject(), true,
    )

    private class Authorization : ControlAuthorization {
        var mode = AgentPermissionMode.SMART_APPROVAL
        var allow = true
        var changeOnUndo = false
        override fun hasActiveController() = false
        override suspend fun effectiveMode() = mode
        override suspend fun authorizeAppControl(
            context: Context,
            info: NexoControlCapabilityInfo,
            parameters: JSONObject,
            permissionMode: AgentPermissionMode,
            settingsOrigin: SettingsControlOrigin?,
            isUndo: Boolean,
        ): Boolean {
            if (isUndo && changeOnUndo) mode = AgentPermissionMode.MANUAL_APPROVAL
            return allow
        }
    }

    private fun registry(auth: Authorization, capability: NexoControlRegistration) =
        object : NexoControlRegistry(auth) {
            init { register(capability) }
        }

    @Test fun privateApiBindingAndContentTypeInvalidatePreviouslyReadSwitches() {
        val action = ApiConnectorAction("post", "Post", "POST", "/post", "{}")
        val draft = ApiConnectorDefinition("test", "test", baseUrl = "https://example.com", actions = listOf(action))
        fun binding(value: ApiConnectorDefinition) =
            ApiConnectorSettingsControlProvider.snapshot(value).getString("binding")
        assertNotEquals(binding(draft), binding(draft.copy(vaultEntryId = "vault")))
        assertNotEquals(binding(draft), binding(draft.copy(allowPrivateEndpoints = true)))
        assertNotEquals(binding(draft), binding(draft.copy(actions = listOf(action.copy(contentType = "text/plain")))))
        assertEquals(binding(draft), binding(draft.copy(enabled = false)))
    }

    @Test fun snapshotCancellationNeverFallsBackToReadAndExecutes() {
        var invoked = false
        val registry = registry(Authorization(), NexoControlRegistration(
            info, read = { JSONObject() }, snapshot = { _, _ -> throw CancellationException("stop") },
            execute = { _, _ -> invoked = true; JSONObject() },
        ))
        assertThrows(CancellationException::class.java) {
            runBlocking { registry.execute(context, info.id, JSONObject()) }
        }
        assertFalse(invoked)
    }

    @Test fun settlementAndUndoUseCommittedSnapshotsWhenAnotherWriterImmediatelyFollows() = runBlocking {
        fun value(number: Int) = JSONObject().put("value", number)
        var live = 1
        val registry = registry(Authorization(), NexoControlRegistration(
            info, snapshot = { _, _ -> value(live) },
            prepare = { _, restore ->
                val initial = live
                PreparedControlMutation(value(initial)) {
                    assertEquals(initial, live)
                    val applied = restore?.getInt("value") ?: 2
                    live = applied + 10
                    ControlCommit(JSONObject(), value(applied))
                }
            },
        ))
        val changed = registry.execute(context, info.id, JSONObject())
        val id = changed.getString("auditId")
        assertEquals(1, changed.getJSONObject("before").getInt("value"))
        assertEquals(2, changed.getJSONObject("after").getInt("value"))
        assertEquals(12, live)
        assertEquals("SETTINGS_CHANGED_SINCE_AUDIT", runCatching { registry.undo(context, id) }.exceptionOrNull()?.message)
        live = 2
        val undone = registry.undo(context, id)
        assertEquals(1, undone.getJSONObject("after").getInt("value"))
        assertEquals(11, live)
    }

    @Test fun denialAndApprovalChangeBlockMutationAndUndo() = runBlocking {
        val auth = Authorization().apply { allow = false }
        var enabled = false
        val registry = registry(auth, NexoControlRegistration(
            info, read = { JSONObject().put("enabled", enabled) },
            rollback = { _, before -> enabled = before.getBoolean("enabled"); JSONObject() },
            execute = { _, _ -> enabled = true; JSONObject() },
        ))
        val denied = runCatching { registry.execute(context, info.id, JSONObject()) }.exceptionOrNull()
        assertEquals("USER_CANCELLED", (denied as NexoControlException).code)
        assertFalse(enabled)
        auth.allow = true
        val id = registry.execute(context, info.id, JSONObject()).getString("auditId")
        auth.changeOnUndo = true
        val changed = runCatching { registry.undo(context, id) }.exceptionOrNull()
        assertEquals("APPROVAL_POLICY_CHANGED", (changed as NexoControlException).code)
        assertTrue(enabled)
    }

    @Test fun undoOfPublicConnectorFieldsPreservesPrivateVaultBinding() = runBlocking {
        val credentials = object : AliasCredentialStore {
            override fun load(alias: String?): String? = error("Unexpected credential read")
            override fun saveReplacing(alias: String, secret: String, retiredAlias: String?): String = error("Unexpected credential write")
            override fun deleteAliases(vararg aliases: String) = error("Unexpected credential revocation")
            override fun encryptedSnapshot(alias: String): String? = error("Unexpected credential snapshot")
            override fun restoreEncryptedSnapshot(alias: String, value: String?) = error("Unexpected credential rollback")
        }
        val store = ConnectorConfigStore(context, credentials)
        val draft = SavedConnectorConfig("one", "before", "rest", "https://example.com", vaultEntryId = "vault")
        val original = store.save(draft)
        val before = ConnectorSettingsControlProvider.snapshot(store, original.id)
        store.save(original.copy(name = "after", enabled = false))
        val setting = ConnectorSettingsControlProvider { ConnectorConfigStore(it, credentials) }.capabilities().single { it.info.id == "settings.connector.configure" }
        checkNotNull(setting.rollback)(context, before)
        val restored = store.load().single { it.id == original.id }
        assertEquals("before", restored.name)
        assertTrue(restored.enabled)
        assertEquals("vault", restored.vaultEntryId)
        assertEquals(original.credentialRevision, restored.credentialRevision)
    }

    @Test fun resolvedIdGovernsPermissionOwnershipEvenWhenCallerAddsWhitespace() = runBlocking {
        var invoked = false
        val capability = NexoControlRegistration(info.copy(id = "settings.agent_permission"),
            execute = { _, _ -> invoked = true; JSONObject() })
        val registry = registry(Authorization(), capability)
        val failure = runCatching { registry.execute(context, " settings.agent_permission ", JSONObject()) }.exceptionOrNull()
        assertEquals("PERMISSION_MODE_LOCAL_USER_ONLY", (failure as NexoControlException).code)
        assertFalse(invoked)
    }
}
