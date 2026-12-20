package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.chat.searchReferences

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SearchSuggestionsViewTest {
    @Test
    fun extractsFormattedCitationsAndDeduplicates() {
        val references = searchReferences("""
            Answer [[1]](<https://example.org/path>)
            来源：
            - [2] [Other](<http://other.example>)
            - [3] [Duplicate](<https://example.org/path>)
            [ordinary](https://example.org/ordinary)
        """.trimIndent())
        assertEquals(listOf("来源 1", "Other"), references.map { it.title })
        assertEquals(listOf("https://example.org/path", "http://other.example"), references.map { it.url })
    }

    @Test
    fun neverOpensActiveSuggestionsLocalSchemesOrCitationsInsideCode() {
        val raw = """
            <script>location='https://example.org'</script>
            [[1]](<javascript:alert(1)>)
            [[2]](<file:///path>)
            [[3]](<https:///no-host>)
            `[[4]](<https://inline.example>)`
            ```markdown
            [[5]](<https://code.example>)
            ```
            ~~~
            - [6] [Code](<https://example.org>)
            ~~~
        """.trimIndent()
        assertEquals(emptyList<Any>(), searchReferences(raw))
    }
}
