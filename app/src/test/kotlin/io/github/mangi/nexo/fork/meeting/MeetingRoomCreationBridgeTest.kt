package io.github.mangi.nexo.fork.meeting

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.nexo.agent.subagent.SubagentProfile

class MeetingRoomCreationBridgeTest {
    @Test fun builtInHostIsAvailableBeforeLoadingAndAfterRepeatedSourceFailure() = runBlocking {
        val initial = MeetingRoomCreationBridge.initialOptions
        assertTrue(initial.catalogLoading && !initial.catalogLoadFailed)
        assertTrue(initial.profiles.any { it.builtIn && it.name == initial.defaultHostProfile })
        assertTrue(initial.profiles.any { it.builtIn && it.name != initial.defaultHostProfile })
        val failures = mutableListOf<Exception>()
        val failed = MeetingRoomCreationBridge.observeOptions({ failures.add(it) }) {
            flow { throw IllegalStateException() }
        }.first()
        assertEquals(2, failures.size)
        assertTrue(failed.catalogLoadFailed && !failed.catalogLoading)
        assertEquals(initial.profiles, failed.profiles)
        assertTrue(failed.models.isEmpty())
    }

    @Test fun initialStoreOpenFailureResubscribesOnceAndUsesRealSettings() = runBlocking {
        var attempts = 0
        val loaded = MeetingRoomCreationBridge.initialOptions.copy(defaultHostProfile = "plan", catalogLoading = false)
        val result = MeetingRoomCreationBridge.observeOptions({ assertTrue(it is IllegalStateException) }) {
            if (++attempts == 1) throw IllegalStateException()
            flowOf(loaded)
        }.first()
        assertEquals(2, attempts)
        assertEquals(loaded, result)
    }

    @Test(expected = CancellationException::class)
    fun cancelledOptionsCollectionNeverRetriesOrReportsFailure() {
        runBlocking {
            MeetingRoomCreationBridge.observeOptions({ throw AssertionError("Cancellation was reported", it) }) {
                flow { throw CancellationException("closed") }
            }.first()
        }
    }


    @Test fun blindComparisonRequiresTwoNonHostParticipantsAndNoWorkflow() {
        val draft = MeetingRoomSelectionDraft("Compare", "host", setOf("host", "one"), blindComparison = true)
        assertTrue(!draft.validate())
        assertTrue(draft.copy(participantProfiles = setOf("host", "one", "two")).validate())
        assertTrue(!draft.copy(participantProfiles = setOf("one", "two"), templateId = "M12").validate())
        assertTrue(draft.copy(blindComparison = null).validate())
    }

    @Test fun blindComparisonDoesNotPreferToolCapabilityForWorkers() {
        val profiles = listOf("host", "one", "two").map { MeetingProfileOption(it, "", true) }
        val noTools = MeetingModelOption("p", "Provider", "plain", "plain", "Plain", supportsTools = false, inModelPool = true)
        val toolModel = noTools.copy(modelId = "tool", modelName = "tool", supportsTools = true, inModelPool = false)
        val draft = MeetingRoomSelectionDraft("Compare", "host", setOf("one", "two"), blindComparison = true)
        val bindings = MeetingRoomCreationBridge.automaticBindings(draft, MeetingRoomCreationOptions(profiles, listOf(noTools, toolModel)))
        assertEquals("plain", bindings["one"]?.modelId)
    }

    @Test fun generatedRemoteProfileCannotOverwriteALocalOrUniqueRemoteName() {
        val first = remote("peer", "one")
        val second = remote("peer", "two")
        val suffix = MeetingRoomCreationBridge.mergeMeetingProfiles(emptyList(), listOf(first, second)).first().name
        val local = MeetingProfileOption(suffix, "local", builtIn = false)
        val reserved = remote("$suffix-2", "three")
        val merged = MeetingRoomCreationBridge.mergeMeetingProfiles(listOf(local), listOf(first, second, reserved))
        assertEquals(4, merged.map { it.name }.distinct().size)
        assertEquals(suffix, merged.first().name)
        assertEquals(reserved, merged.last())
        assertEquals("$suffix-3", merged[1].name)
    }

    @Test fun everyMeetingPurposeCanStartWithOnlyAHostAndStillResolvesItsModel() {
        val host = MeetingProfileOption("meeting-host", "主持", true)
        val model = MeetingModelOption("p", "Provider", "m", "model", "Model", supportsTools = true)
        for (workflow in listOf(null) + MeetingWorkflowCatalog.all.map { it.id }) {
            val draft = MeetingRoomSelectionDraft("Host only", host.name, emptySet(), templateId = workflow)
            assertTrue(draft.validate())
            assertEquals(setOf(host.name), MeetingRoomCreationBridge.automaticBindings(draft,
                MeetingRoomCreationOptions(listOf(host), listOf(model))).keys)
        }
    }
    @Test
    fun defaultHostHonorsSavedLocalChoiceAndNeverFallsBackToTheFirstExpert() {
        val profiles = MeetingRoomCreationBridge.profileOptions(SubagentProfile.BUILTIN_PROFILES) +
            MeetingProfileOption("my-host", "用户主持", false)
        assertEquals("my-host", MeetingRoomCreationBridge.resolveDefaultHost("my-host", profiles))
        assertEquals("meeting-host", MeetingRoomCreationBridge.resolveDefaultHost("removed-host", profiles.reversed()))
        assertEquals("主持协调", profiles.first { it.name == "meeting-host" }.displayName)
    }

    @Test
    fun automaticHostPrefersStructuredReasoningWhileExplicitBindingsStillWin() {
        val ordinary = MeetingModelOption("p", "Provider", "fast", "fast", "Fast", supportsTools = true)
        val reasoning = ordinary.copy(modelId = "reason", modelName = "reason", supportsReasoning = true, structuredOutput = true)
        val profiles = MeetingRoomCreationBridge.profileOptions(SubagentProfile.BUILTIN_PROFILES)
        val options = MeetingRoomCreationOptions(profiles, listOf(ordinary, reasoning))
        val draft = MeetingRoomSelectionDraft("Review", "meeting-host", setOf("explore"))
        assertEquals("reason", MeetingRoomCreationBridge.automaticBindings(draft, options)["meeting-host"]?.modelId)
        assertEquals("fast", MeetingRoomCreationBridge.automaticBindings(draft.copy(modelOverrides = mapOf("meeting-host" to ordinary)), options)["meeting-host"]?.modelId)
    }

    @Test
    fun remoteAgentsWithTheSameDisplayNameRetainDistinctStableProfiles() {
        val local = MeetingProfileOption("lead", "host", builtIn = true)
        val first = remote(name = "Research · A2A", id = "remote-a")
        val second = remote(name = "Research · A2A", id = "remote-b")

        val merged = MeetingRoomCreationBridge.mergeMeetingProfiles(
            localProfiles = listOf(local),
            remoteProfiles = listOf(first, second),
        )

        assertEquals(3, merged.size)
        assertEquals("lead", merged.first().name)
        assertEquals(listOf("remote-a", "remote-b"), merged.drop(1).map { it.remoteAgentId })
        assertNotEquals(merged[1].name, merged[2].name)
        assertTrue(merged.drop(1).all { it.name.startsWith("Research · A2A · ") })
    }

    @Test
    fun uniqueRemoteIdentityKeepsTheExistingCompatibleProfileName() {
        val remote = remote(name = "Research · A2A", id = "remote-a")

        val merged = MeetingRoomCreationBridge.mergeMeetingProfiles(emptyList(), listOf(remote))

        assertEquals(listOf(remote), merged)
    }

    private fun remote(name: String, id: String) = MeetingProfileOption(
        name = name,
        summary = "https://agent.example/$id",
        builtIn = false,
        remoteAgentId = id,
    )
}
