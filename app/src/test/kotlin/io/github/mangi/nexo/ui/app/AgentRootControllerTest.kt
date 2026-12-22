package io.github.mangi.nexo.ui.app

import android.Manifest
import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import androidx.compose.runtime.saveable.SaverScope
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.screens.tasks.AutomationConversationDraft
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import top.yukonga.miuix.kmp.nav.core.navBackStackOf

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentRootControllerTest {
    @Test
    fun deletingAnIdentifiedConversationClosesOnlyItsOwnBrowser() {
        val controller = newController()
        val deleted = mutableListOf<String>()
        controller.pushRoute(AppRoute.Browser("current"))
        controller.deleteConversation("other") { deleted.add(it) }
        assertEquals(AppRoute.Browser("current"), controller.backStack.last())
        controller.deleteConversation("current") { deleted.add(it) }
        assertEquals(listOf(AppRoute.Home), controller.backStack.toList())
        assertEquals(listOf("other", "current"), deleted)
    }

    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Main.immediate)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun pushRouteDeduplicatesAndPopRouteFinishesOnlyAtRoot() {
        var finished = 0
        val controller = newController(onFinishActivity = { finished++ })

        controller.conversationPaneOpen = true
        controller.pushRoute(AppRoute.Tools)
        controller.pushRoute(AppRoute.Tools)
        controller.pushRoute(AppRoute.Permissions, restoreConversationPaneOnBack = false)

        assertEquals(listOf(AppRoute.Home, AppRoute.Tools, AppRoute.Permissions), controller.backStack.toList())
        assertFalse(controller.conversationPaneOpen)

        controller.popRoute()
        assertEquals(listOf(AppRoute.Home, AppRoute.Tools), controller.backStack.toList())
        assertEquals(0, finished)

        controller.popRoute()
        assertEquals(listOf(AppRoute.Home), controller.backStack.toList())
        assertEquals(0, finished)

        controller.popRoute()
        assertEquals(listOf(AppRoute.Home), controller.backStack.toList())
        assertEquals(1, finished)
    }

    @Test
    fun settingsOpenImmediatelyWithoutAnyPluginSelection() {
        val controller = newController()
        controller.conversationPaneOpen = true
        controller.pushRoute(AppRoute.Settings)
        assertEquals(listOf(AppRoute.Home, AppRoute.Settings), controller.backStack.toList())
        assertEquals(false, controller.conversationPaneOpen)
    }

    @Test
    fun pushSettingsAwaitsReadinessOnceAndSkipsWhenStackChanges() {
        val readyGate = CompletableDeferred<Unit>()
        var awaitCalls = 0
        val controller = newController(
            isSettingsReady = { false },
            awaitSettingsReady = {
                awaitCalls++
                readyGate.await()
            },
        )

        controller.conversationPaneOpen = true
        controller.pushRoute(AppRoute.Settings, restoreConversationPaneOnBack = false)
        controller.pushRoute(AppRoute.Settings, restoreConversationPaneOnBack = false)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, awaitCalls)
        assertEquals(listOf(AppRoute.Home), controller.backStack.toList())

        readyGate.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(AppRoute.Home, AppRoute.Settings), controller.backStack.toList())
        assertFalse(controller.conversationPaneOpen)

        val cancelledGate = CompletableDeferred<Unit>()
        val cancellingController = newController(
            isSettingsReady = { false },
            awaitSettingsReady = { cancelledGate.await() },
        )
        cancellingController.pushRoute(AppRoute.Settings)
        cancellingController.pushRoute(AppRoute.Tools)
        cancelledGate.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(AppRoute.Home, AppRoute.Tools), cancellingController.backStack.toList())
    }

    @Test
    fun selectAndCreateConversationExitMeetingModeAndReturnHome() {
        val selectedIds = mutableListOf<String>()
        var createdCount = 0
        var clearedFocus = 0
        val controller = newController(
            onSelectConversationState = { selectedIds += it },
            onCreateConversationState = { createdCount++ },
            onClearFocus = { clearedFocus++ },
        )

        controller.pushRoute(AppRoute.Tools)
        controller.activeMeetingRoomId = "room-1"
        controller.conversationPaneShowsMeetings = true
        controller.conversationPaneOpen = true

        val inbox = io.github.mangi.nexo.application.approval.PendingApprovalInboxService
        inbox.openSheet("old")
        controller.contextBudgetConversationId = "old"
        controller.selectConversation("conv-42")
        assertFalse(inbox.sheetOpen.value)
        assertNull(controller.contextBudgetConversationId)
        assertEquals(listOf("conv-42"), selectedIds)
        assertNull(controller.activeMeetingRoomId)
        assertFalse(controller.conversationPaneShowsMeetings)
        assertFalse(controller.conversationPaneOpen)
        assertEquals(listOf(AppRoute.Home), controller.backStack.toList())

        controller.pushRoute(AppRoute.Memory)
        controller.activeMeetingRoomId = "room-2"
        controller.conversationPaneShowsMeetings = true
        controller.conversationPaneOpen = true

        inbox.openSheet("conv-42")
        controller.contextBudgetConversationId = "conv-42"
        controller.createConversation()
        assertNull(controller.contextBudgetConversationId)
        assertFalse(inbox.sheetOpen.value)
        assertEquals(io.github.zhh_lgtm.nexo.application.api.WorkflowMode.CHAT, emptyChatState(false).workflowMode)
        assertEquals(1, createdCount)
        assertEquals(2, clearedFocus)
        assertNull(controller.activeMeetingRoomId)
        assertFalse(controller.conversationPaneShowsMeetings)
        assertFalse(controller.conversationPaneOpen)
        assertEquals(listOf(AppRoute.Home), controller.backStack.toList())
    }

    @Test
    fun lateMeetingLookupCannotRestoreAnOverlayAfterAConversationSwitch() {
        for (blank in listOf(true, false)) {
            val lookup = CompletableDeferred<String?>()
            val controller = newController(findFirstActiveMeetingRoomId = { lookup.await() })
            controller.selectHomeMode(showMeetings = true)
            shadowOf(Looper.getMainLooper()).idle()
            if (blank) controller.createConversation() else controller.selectConversation("other")
            lookup.complete(if (blank) null else "stale")
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(controller.createMeetingRoomDialogOpen)
            assertFalse(controller.conversationPaneShowsMeetings)
            assertNull(controller.activeMeetingRoomId)
        }
    }

    @Test
    fun selectHomeModeSwitchesBetweenChatPreferredMeetingFirstActiveAndCreateDialog() {
        var firstActiveRoom: String? = "room-first"
        val controller = newController(findFirstActiveMeetingRoomId = { firstActiveRoom })

        controller.pushRoute(AppRoute.Tools)
        controller.conversationPaneOpen = true
        controller.meetingArchiveViewOpen = true

        // Resolve first active meeting room asynchronously when none is selected.
        controller.selectHomeMode(showMeetings = true, closePane = false)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(AppRoute.Home), controller.backStack.toList())
        assertTrue(controller.conversationPaneOpen)
        assertTrue(controller.conversationPaneShowsMeetings)
        assertFalse(controller.meetingArchiveViewOpen)
        assertEquals("room-first", controller.activeMeetingRoomId)
        assertFalse(controller.createMeetingRoomDialogOpen)

        // Switching to a preferred room updates activeMeetingRoomId and closes the pane.
        controller.selectHomeMode(showMeetings = true, preferredMeetingRoomId = "room-99", closePane = true)
        assertEquals("room-99", controller.activeMeetingRoomId)
        assertFalse(controller.conversationPaneOpen)

        // Switching back to chat clears active meeting room.
        controller.selectHomeMode(showMeetings = false)
        assertNull(controller.activeMeetingRoomId)
        assertFalse(controller.conversationPaneShowsMeetings)

        // Opening meetings when no active room exists opens the create dialog.
        firstActiveRoom = null
        controller.selectHomeMode(showMeetings = true)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(controller.activeMeetingRoomId)
        assertTrue(controller.createMeetingRoomDialogOpen)
        assertTrue(controller.conversationPaneShowsMeetings)

        // Dismissing create dialog with no active room resets meetings tab to chat.
        controller.dismissCreateMeetingRoomDialog()
        assertFalse(controller.createMeetingRoomDialogOpen)
        assertFalse(controller.conversationPaneShowsMeetings)
    }

    @Test
    fun meetingSelectionAndOverlayHelpersUpdateStateAndResetKeysConsistently() {
        var openedBrowser = 0
        val controller = newController(onOpenBrowserActivity = { openedBrowser++ })

        controller.pushRoute(AppRoute.MeetingRooms())
        controller.conversationPaneOpen = true
        controller.openArchivedMeeting("room-archived")
        assertEquals("room-archived", controller.activeMeetingRoomId)
        assertTrue(controller.conversationPaneShowsMeetings)
        assertTrue(controller.meetingArchiveViewOpen)
        assertFalse(controller.conversationPaneOpen)
        assertEquals(listOf(AppRoute.Home), controller.backStack.toList())

        controller.pushRoute(AppRoute.Tools)
        controller.openMeetingRoomFromList("room-list")
        assertEquals("room-list", controller.activeMeetingRoomId)
        assertTrue(controller.conversationPaneShowsMeetings)
        assertFalse(controller.meetingArchiveViewOpen)
        assertEquals(listOf(AppRoute.Home), controller.backStack.toList())

        val draft = AutomationConversationDraft(
            prompt = "Summarize meeting",
            memorySubject = "meeting:room-list",
            omittedAttachments = false,
        )
        controller.taskToOpen = "task-old"
        controller.openTaskCenterWithDraft(draft)
        assertEquals(draft, controller.automationConversationDraft)
        assertNull(controller.taskToOpen)
        assertEquals(listOf(AppRoute.Home, AppRoute.TaskCenter), controller.backStack.toList())

        controller.closeTaskCenter()
        assertNull(controller.automationConversationDraft)
        assertNull(controller.taskToOpen)
        assertEquals(listOf(AppRoute.Home), controller.backStack.toList())

        assertEquals(0, controller.navigationResetKey)
        controller.popToHomeAndResetIfNeeded()
        assertEquals(0, controller.navigationResetKey)

        controller.pushRoute(AppRoute.Characters)
        controller.pushRoute(AppRoute.CharacterDetail("char-1"))
        controller.returnHomeWithReset()
        assertEquals(1, controller.navigationResetKey)
        assertEquals(listOf(AppRoute.Home), controller.backStack.toList())

        controller.openConversationBrowser()
        assertEquals(1, openedBrowser)

        controller.createMeetingRoomDialogOpen = true
        controller.onMeetingRoomCreated("room-created")
        assertFalse(controller.createMeetingRoomDialogOpen)
        assertEquals("room-created", controller.activeMeetingRoomId)
        assertTrue(controller.conversationPaneShowsMeetings)
        assertFalse(controller.meetingArchiveViewOpen)
        assertFalse(controller.conversationPaneOpen)
    }

    @Test
    fun requestedIndividualPermissionsSaverRoundTripsThroughAndroidBundleAndParcel() {
        val bundleSafeScope = SaverScope { value ->
            value is String || (value is ArrayList<*> && value.all { it is String })
        }
        val permissions = setOf(
            Manifest.permission.CAMERA,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.RECORD_AUDIO,
        )

        val saved = with(RequestedIndividualPermissionsSaver) { bundleSafeScope.save(permissions) }
        assertNotNull(saved)
        assertTrue("Expected ArrayList for Bundle safety, got ${saved?.javaClass}", saved is ArrayList<*>)

        @Suppress("UNCHECKED_CAST")
        val bundle = Bundle().apply {
            putStringArrayList("requested_permissions", saved as ArrayList<String>)
        }
        val parcel = Parcel.obtain()
        val restoredList = try {
            parcel.writeBundle(bundle)
            parcel.setDataPosition(0)
            parcel.readBundle(javaClass.classLoader)?.getStringArrayList("requested_permissions")
        } finally {
            parcel.recycle()
        }

        assertNotNull(restoredList)
        assertEquals(permissions, RequestedIndividualPermissionsSaver.restore(restoredList!!))
    }

    @Test
    fun requestedIndividualPermissionsSaverHandlesEmptyAndDuplicateRestoresSafely() {
        val scope = SaverScope { value -> value is String }
        assertNull(with(RequestedIndividualPermissionsSaver) { scope.save(emptySet()) })
        assertEquals(emptySet<String>(), RequestedIndividualPermissionsSaver.restore(emptyList<String>()))

        val state = PermissionItemActionState()
        state.requestedIndividualPermissions = state.requestedIndividualPermissions + Manifest.permission.CAMERA
        val saved = with(RequestedIndividualPermissionsSaver) { scope.save(state.requestedIndividualPermissions) }
        assertNotNull(saved)
        assertEquals(
            setOf(Manifest.permission.CAMERA),
            RequestedIndividualPermissionsSaver.restore(saved!!),
        )
        assertEquals(
            setOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
            RequestedIndividualPermissionsSaver.restore(
                arrayListOf(
                    Manifest.permission.CAMERA,
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.CAMERA,
                ),
            ),
        )
    }

    private fun newController(
        onSelectConversationState: (String) -> Unit = {},
        onCreateConversationState: () -> Unit = {},
        onClearFocus: () -> Unit = {},
        onFinishActivity: () -> Unit = {},
        onOpenBrowserActivity: () -> Unit = {},
        isSettingsReady: () -> Boolean = { true },
        awaitSettingsReady: suspend () -> Unit = {},
        findFirstActiveMeetingRoomId: suspend () -> String? = { null },
    ): AgentRootController = AgentRootController(
        backStack = navBackStackOf(AppRoute.Home),
        scope = scope,
        onSelectConversationState = onSelectConversationState,
        onCreateConversationState = onCreateConversationState,
        onClearFocus = onClearFocus,
        onFinishActivity = onFinishActivity,
        onOpenBrowserActivity = onOpenBrowserActivity,
        isSettingsReady = isSettingsReady,
        awaitSettingsReady = awaitSettingsReady,
        findFirstActiveMeetingRoomId = findFirstActiveMeetingRoomId,
    )
}
