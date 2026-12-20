package io.github.mangi.nexo.data.repository

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.agent.terminal.LinuxDistribution
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentPaths
import io.github.mangi.nexo.agent.terminal.LinuxExecutionBackend
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentSettingsRepository
import java.io.File
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class LinuxEnvironmentSettingsRepositoryTest {
    @Before
    fun setUp() {
        SettingsDataStore.init(RuntimeEnvironment.getApplication())
    }
    @Test
    fun firstExecutionReadsPersistedSelectionEvenWhenStartupCacheIsStale() = runBlocking {
        val context = RuntimeEnvironment.getApplication().applicationContext as Context
        val beforeDistribution = SettingsDataStore.linuxDistributionFlow().first()
        val beforeBackend = SettingsDataStore.linuxBackendFlow("ubuntu.explicit").first()
        try {
            LinuxEnvironmentSettingsRepository.select(LinuxDistribution.UBUNTU)
            LinuxEnvironmentSettingsRepository.selectBackend(LinuxDistribution.UBUNTU, LinuxExecutionBackend.CHROOT)
            // Persisted settings exist before asynchronous application warm-up has refreshed caches.
            SettingsDataStore.setLinuxDistribution(LinuxDistribution.UBUNTU.wireName)
            SettingsDataStore.setLinuxBackend("ubuntu.explicit", LinuxExecutionBackend.PROOT.wireName)
            val selected = LinuxEnvironmentSettingsRepository.executionSelection(context)
            assertEquals(LinuxDistribution.UBUNTU, selected.distribution)
            assertEquals(LinuxExecutionBackend.PROOT, selected.backend)
            assertEquals(LinuxDistribution.UBUNTU, LinuxEnvironmentSettingsRepository.current(context))
            assertEquals(LinuxExecutionBackend.PROOT, LinuxEnvironmentSettingsRepository.backend(context, LinuxDistribution.UBUNTU))
        } finally {
            SettingsDataStore.setLinuxDistribution(beforeDistribution)
            SettingsDataStore.setLinuxBackend("ubuntu.explicit", beforeBackend)
            LinuxEnvironmentSettingsRepository.initialize(context)
        }
    }

    @Test
    fun backendSelectionPersistsWithoutMovingOrDeletingEitherEnvironment() = runBlocking {
        val context = RuntimeEnvironment.getApplication().applicationContext as Context
        val distribution = LinuxDistribution.DEBIAN
        val before = SettingsDataStore.linuxBackendFlow("ubuntu.explicit").first()
        val legacy = LinuxEnvironmentPaths.legacyEnvironmentDir(context, distribution, LinuxExecutionBackend.CHROOT).resolve("rootfs")
        val ordinary = LinuxEnvironmentPaths.legacyEnvironmentDir(context, distribution, LinuxExecutionBackend.PROOT).resolve("rootfs")
        legacy.mkdirs()
        ordinary.mkdirs()
        val legacyData = File(legacy, "backend-test-data")
        val ordinaryData = File(ordinary, "backend-test-data")
        legacyData.writeText("existing root data")
        ordinaryData.writeText("ordinary data")
        try {
            LinuxEnvironmentSettingsRepository.selectBackend(distribution, LinuxExecutionBackend.PROOT)
            LinuxEnvironmentSettingsRepository.initialize(context)
            assertEquals(LinuxEnvironmentPaths.sharedUbuntuRootfsDir(context), LinuxEnvironmentPaths.rootfsDir(context, distribution))
            assertEquals("proot", SettingsDataStore.linuxBackendFlow("ubuntu.explicit").first())
            LinuxEnvironmentSettingsRepository.selectBackend(distribution, LinuxExecutionBackend.CHROOT)
            assertEquals(LinuxEnvironmentPaths.sharedUbuntuRootfsDir(context), LinuxEnvironmentPaths.rootfsDir(context, distribution))
            assertEquals("existing root data", legacyData.readText())
            assertEquals("ordinary data", ordinaryData.readText())
        } finally {
            legacyData.delete()
            ordinaryData.delete()
            SettingsDataStore.setLinuxBackend("ubuntu.explicit", before)
            LinuxEnvironmentSettingsRepository.initialize(context)
        }
    }

    @Test
    fun selectionRoundTripsThroughDataStoreAndLegacyAlpineAndDebianFallBackToUbuntu() = runBlocking {
        val context = RuntimeEnvironment.getApplication().applicationContext as Context
        val before = SettingsDataStore.linuxDistributionFlow().first()
        try {
            SettingsDataStore.setLinuxDistribution("alpine")
            assertEquals(LinuxDistribution.UBUNTU, LinuxEnvironmentSettingsRepository.selectedFlow(context).first())
            assertEquals(LinuxDistribution.UBUNTU, LinuxEnvironmentSettingsRepository.executionSelection(context).distribution)
            assertEquals(LinuxDistribution.UBUNTU, LinuxEnvironmentSettingsRepository.current(context))

            SettingsDataStore.setLinuxDistribution("debian")
            assertEquals(LinuxDistribution.UBUNTU, LinuxEnvironmentSettingsRepository.selectedFlow(context).first())
            assertEquals(LinuxDistribution.UBUNTU, LinuxEnvironmentSettingsRepository.executionSelection(context).distribution)

            LinuxEnvironmentSettingsRepository.select(LinuxDistribution.UBUNTU)
            assertEquals(LinuxDistribution.UBUNTU, LinuxEnvironmentSettingsRepository.selectedFlow(context).first())
            assertEquals(LinuxDistribution.UBUNTU, LinuxEnvironmentSettingsRepository.current(context))
        } finally {
            SettingsDataStore.setLinuxDistribution(before)
            LinuxEnvironmentSettingsRepository.initialize(context)
        }
    }
}
