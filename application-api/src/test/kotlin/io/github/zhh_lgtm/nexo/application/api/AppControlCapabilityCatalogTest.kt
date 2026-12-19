package io.github.zhh_lgtm.nexo.application.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class AppControlCapabilityCatalogTest {
    private data class Entry(val key: AppControlCapabilityCatalog.Key, val binding: Any = Any())
    private val catalog = AppControlCapabilityCatalog(Entry::key)

    private fun entry(id: String, category: String, title: String, summary: String = "") =
        Entry(AppControlCapabilityCatalog.Key(id, category, title, summary))

    @Test fun listAndSearchPreserveOrderingCategoryFilterAndHostBinding() {
        val shortcut = entry("navigation.shortcuts", "navigation", "Shortcuts", "Find a phrase")
        val input = entry("settings.input", "settings", "Input", "Keyboard")
        val phrase = entry("settings.phrase", "settings", "Phrase", "Text")
        catalog.registerProvider("shell.settings") { listOf(phrase, input) }
        catalog.register(shortcut)
        catalog.registerProvider("shell.settings") { error("Duplicate provider must not reload") }

        assertEquals(listOf(shortcut, input, phrase), catalog.list())
        assertEquals(listOf(input, phrase), catalog.list(" SETTInGS "))
        assertEquals(listOf(phrase, shortcut), catalog.search(" PHRASE "))
        assertEquals(listOf(input), catalog.search("keyboard"))
        assertEquals(catalog.list(), catalog.search(" "))
        assertSame(shortcut.binding, catalog.find(" navigation.shortcuts ")?.binding)
        assertNull(catalog.find("navigation.missing"))
    }

    @Test fun invalidAndDuplicateCapabilityIdsKeepTheirErrorContracts() {
        val invalid = assertThrows(IllegalArgumentException::class.java) {
            catalog.register(entry("settings", "settings", "No namespace"))
        }
        assertEquals("Invalid app control capability id: settings", invalid.message)
        val provider = assertThrows(IllegalArgumentException::class.java) {
            catalog.registerProvider("UPPER") { error("Invalid id must not load") }
        }
        assertEquals("Invalid app control provider id: UPPER", provider.message)
        catalog.register(entry("settings.input", "settings", "Input"))
        val duplicate = assertThrows(IllegalStateException::class.java) {
            catalog.register(entry("settings.input", "settings", "Different input"))
        }
        assertEquals("Duplicate app control capability: settings.input", duplicate.message)
    }

    @Test fun rejectedRegistrationCannotReplaceAnExistingBindingOrLeaveAPartialProvider() {
        val existing = entry("settings.input", "settings", "original")
        val replacement = entry("settings.input", "settings", "new")
        val fresh = entry("settings.new", "settings", "fresh")
        catalog.register(existing)
        assertThrows(IllegalStateException::class.java) { catalog.register(replacement) }
        assertSame(existing, catalog.find("settings.input"))
        assertThrows(IllegalStateException::class.java) {
            catalog.registerProvider("extra.settings") { listOf(fresh, replacement) }
        }
        assertSame(existing, catalog.find("settings.input"))
        assertNull(catalog.find("settings.new"))
        catalog.registerProvider("extra.settings") { listOf(fresh) }
        assertSame(fresh, catalog.find("settings.new"))
    }

    @Test fun loaderFailureAndDuplicateIdsInOneBatchBothAllowRetry() {
        val item = entry("settings.demo", "settings", "demo")
        assertThrows(IllegalStateException::class.java) {
            catalog.registerProvider("extra.settings") { error("loading failed") }
        }
        assertThrows(IllegalStateException::class.java) {
            catalog.registerProvider("extra.settings") { listOf(item, item) }
        }
        assertNull(catalog.find("settings.demo"))
        catalog.registerProvider("extra.settings") { listOf(item) }
        assertSame(item, catalog.find("settings.demo"))
    }
}
