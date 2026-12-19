package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.storage.NexoMetricsDatabase
import android.app.Application
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowApplication

/** AndroidTestEnvironment invokes onTerminate before resetting native SQLite and the sandbox. */
@Implements(Application::class)
class MetricsTestApplicationShadow : ShadowApplication() {
    @RealObject private lateinit var application: Application

    @Implementation
    protected fun onTerminate() {
        try {
            Shadow.directlyOn<Void, Application>(application, Application::class.java, "onTerminate")
        } finally {
            NexoMetricsDatabase.closeForTests(terminatedApplication = application)
        }
    }
}
