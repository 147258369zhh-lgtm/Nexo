package io.github.mangi.nexo.agent.accessibility

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextWaitSignalTest {
    private val signal = TextWaitSignal(0)

    @Test fun onlyTargetDisplayAdvancesTheScanRevision() {
        val before = signal.beforeScan(null, 0)
        signal.onChange(3)
        signal.onChange(-1)
        assertEquals(before, signal.beforeScan(before, 0))
        signal.onChange(0)
        val changed = signal.beforeScan(before, 350)
        assertTrue(changed > before)
        // One observer cannot consume the signal on behalf of another.
        assertEquals(changed, signal.beforeScan(before, 350))
    }

    @Test fun targetEventReleasesAWaitingScan() {
        val before = signal.beforeScan(null, 0)
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        try {
            val scan = executor.submit<Long> {
                entered.countDown()
                signal.beforeScan(before, 350)
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            signal.onChange(0)
            assertTrue(scan.get(2, TimeUnit.SECONDS) > before)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun virtualDisplaysKeepIndependentRevisions() {
        val changes = TextWaitSignal()
        val first = changes.beforeScan(null, 0, displayId = 4)
        val second = changes.beforeScan(null, 0, displayId = 5)
        changes.onChange(5)
        assertEquals(first, changes.beforeScan(first, 0, displayId = 4))
        val updatedSecond = changes.beforeScan(second, 0, displayId = 5)
        assertTrue(updatedSecond > second)
        changes.onChange(4)
        assertTrue(changes.beforeScan(first, 0, displayId = 4) > first)
        assertEquals(updatedSecond, changes.beforeScan(updatedSecond, 0, displayId = 5))
    }

    @Test fun missingEventAllowsTimedRescanAndInterruptCancelsWait() {
        val revision = signal.beforeScan(null, 0)
        val start = System.nanoTime()
        assertEquals(revision, signal.beforeScan(revision, 15))
        assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(15))
        val executor = Executors.newSingleThreadExecutor()
        try {
            val interrupted = executor.submit<Boolean> {
                Thread.currentThread().interrupt()
                try { signal.beforeScan(revision, 350); false } catch (_: InterruptedException) { true }
            }
            assertTrue(interrupted.get(2, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun textAndDescriptionRetainTheirMatchingRules() {
        assertTrue(TextWaitQuery("LOAD", true, "contains").matches("", "loading"))
        assertFalse(TextWaitQuery("LOAD", false, "contains").matches("", "loading"))
        assertFalse(TextWaitQuery("LOAD", true, "exact").matches("load", "LOADING"))
        assertTrue(TextWaitQuery("Lo", false, "prefix").matches("Loading", ""))
        assertTrue(TextWaitQuery("item [0-9]+", false, "regex").matches("item 4", ""))
        assertFalse(TextWaitQuery("[", true, "regex").matches("a", "b"))
    }
}
