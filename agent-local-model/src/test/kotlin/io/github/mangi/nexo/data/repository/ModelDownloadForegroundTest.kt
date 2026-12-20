package io.github.mangi.nexo.data.repository

import android.app.ForegroundServiceStartNotAllowedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ModelDownloadForegroundTest {
    @Test
    fun onlyExpectedRomFailuresAreDowngraded() = runBlocking {
        for (failure in listOf(SecurityException("denied"), IllegalStateException("unavailable"))) {
            var reported: Exception? = null
            runForegroundNotification({ reported = it }) { throw failure }
            assertSame(failure, reported)
        }
        for (failure in listOf(
            ForegroundServiceStartNotAllowedException("blocked"),
            CancellationException("cancelled"),
            UnsupportedOperationException("unexpected"),
        )) {
            try {
                runForegroundNotification({ fail("unexpected downgrade") }) { throw failure }
                fail("expected exception")
            } catch (actual: Exception) {
                assertSame(failure, actual)
            }
        }
    }
}
