package io.github.mangi.nexo.agent.model

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [36], application = android.app.Application::class)
class LocalEngineResourceTest {
    @Test fun failedReapIsNotReportedAsSuccessful() {
        assertFalse(LocalHostProcessReaper.reap(5001, 4242) { throw SecurityException("denied") })
    }

    @Test fun memoryAdmissionNeverWrapsForCorruptCatalogSizes() {
        assertEquals(0L, estimateLocalModelRam(-1L))
        assertEquals(13L, estimateLocalModelRam(10L))
        assertEquals(14L, estimateLocalModelRam(11L))
        assertEquals(Long.MAX_VALUE, estimateLocalModelRam(Long.MAX_VALUE))
    }

    @Test
    fun processReaperRefusesToKillSelfOrNonPositivePidsAndKillsRemoteWorkerPids() {
        val killed = mutableListOf<Int>()
        val myPid = 4242

        assertFalse(LocalHostProcessReaper.shouldReap(0, myPid))
        assertFalse(LocalHostProcessReaper.shouldReap(-1, myPid))
        assertFalse(LocalHostProcessReaper.shouldReap(myPid, myPid))
        assertTrue(LocalHostProcessReaper.shouldReap(5001, myPid))

        assertFalse(LocalHostProcessReaper.reap(0, myPid) { killed += it })
        assertFalse(LocalHostProcessReaper.reap(-99, myPid) { killed += it })
        assertFalse(LocalHostProcessReaper.reap(myPid, myPid) { killed += it })
        assertTrue(killed.isEmpty())

        assertTrue(LocalHostProcessReaper.reap(5001, myPid) { killed += it })
        assertEquals(listOf(5001), killed)
    }
}
