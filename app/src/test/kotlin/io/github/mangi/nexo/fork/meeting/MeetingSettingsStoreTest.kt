package io.github.mangi.nexo.fork.meeting

import android.app.Application
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class MeetingSettingsStoreTest {
    @Test
    fun meetingSettingsClampUnsafeValuesAndExposeRuntimeDefaults() {
        val store = MeetingSettingsStore.get(RuntimeEnvironment.getApplication())
        try {
            store.update {
                it.copy(
                    autoDispatchWithoutMention = false,
                    maxParallelParticipants = 99,
                    autoFollowMessages = false,
                    summaryPreviewLines = 99,
                    meetingAutoCompactionEnabled = false,
                    requestTimeoutSeconds = 1,
                    fallbackToAllAgents = false,
                    autoSummarizeResults = false,
                )
            }

            assertFalse(store.current.autoDispatchWithoutMention)
            assertFalse(store.current.autoFollowMessages)
            assertFalse(store.current.meetingAutoCompactionEnabled)
            assertFalse(store.current.fallbackToAllAgents)
            assertFalse(store.current.autoSummarizeResults)
            assertEquals(8, store.current.maxParallelParticipants)
            assertEquals(1, store.current.summaryPreviewLines)
            assertEquals(60, store.current.requestTimeoutSeconds)
        } finally {
            store.update { MeetingSettings() }
        }
    }

    @Test fun concurrentUpdatesPreserveEachOthersChanges() {
        val store = MeetingSettingsStore.get(RuntimeEnvironment.getApplication())
        val original = store.current
        val executor = Executors.newFixedThreadPool(2)
        val transforming = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            store.update { MeetingSettings() }
            val first = executor.submit {
                store.update {
                    transforming.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    it.copy(autoFollowMessages = false)
                }
            }
            check(transforming.await(5, TimeUnit.SECONDS))
            val second = executor.submit {
                secondStarted.countDown()
                store.update { it.copy(autoSummarizeResults = false) }
            }
            check(secondStarted.await(5, TimeUnit.SECONDS))
            release.countDown()
            first.get(5, TimeUnit.SECONDS)
            second.get(5, TimeUnit.SECONDS)
            assertFalse(store.current.autoFollowMessages)
            assertFalse(store.current.autoSummarizeResults)
        } finally {
            release.countDown()
            executor.shutdownNow()
            store.update { original }
        }
    }
}
