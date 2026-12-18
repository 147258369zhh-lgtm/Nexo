package io.github.mangi.nexo.data.repository

import android.app.Application
import android.app.LocaleManager
import android.os.LocaleList
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LanguageSettingsRepositoryTest {
    @Test fun followsSystemSelectionAndRejectsUnsupportedLocalesWithoutOverwritingIt() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(LocaleManager::class.java)
        val repository = LanguageSettingsRepository(app)
        manager.applicationLocales = LocaleList(Locale.JAPAN)
        assertEquals(Locale.JAPAN, repository.selectedLocale())
        assertThrows(IllegalArgumentException::class.java) {
            repository.selectLocale(Locale.forLanguageTag("qaa-XZ"))
        }
        assertEquals(Locale.JAPAN, repository.selectedLocale())
        repository.selectLocale(null)
        assertNull(repository.selectedLocale())
        assertEquals(LocaleList.getEmptyLocaleList(), manager.applicationLocales)
    }
}
