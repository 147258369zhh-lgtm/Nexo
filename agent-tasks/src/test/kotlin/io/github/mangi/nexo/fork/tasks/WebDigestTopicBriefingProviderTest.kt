package io.github.mangi.nexo.fork.tasks

import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebDigestTopicBriefingProviderTest {
    @Test fun topicsShareOneClientAndKeepOrderLimitsAndOfflineFallback() = runBlocking {
        var opens = 0
        var closes = 0
        val provider = WebDigestTopicBriefingProvider(
            openClient = {
                opens++
                Closeable { closes++ }
            },
            execute = { name, args ->
                assertEquals("web_search", name)
                assertEquals(3, args.getInt("max_results"))
                assertEquals(0, closes)
                if (args.getString("query") == "offline") {
                    JSONObject().put("ok", false).toString()
                } else {
                    val items = JSONArray().put(JSONObject().put("title", " "))
                    repeat(4) {
                        items.put(
                            JSONObject()
                                .put("title", "x".repeat(81))
                                .put("snippet", "y".repeat(121))
                                .put("url", "z".repeat(241)),
                        )
                    }
                    JSONObject().put("ok", true).put("results", items).toString()
                }
            },
        )
        assertTrue(provider.fetchBriefings(listOf(" "), 0).isEmpty())
        assertEquals(0, opens)
        val result = provider.fetchBriefings(listOf(" Key ", "KEY", "offline"), 0)
        assertEquals(listOf("Key", "offline"), result.map { it.topic })
        assertEquals(3, result.first().highlights.size)
        assertEquals(DigestTopicHighlight("x".repeat(80), "y".repeat(120), "z".repeat(240)), result.first().highlights.first())
        assertEquals(DigestTopicBriefing.offlineFallback("offline"), result.last())
        assertEquals(1, opens)
        assertEquals(1, closes)
    }

    @Test fun onlyWebReportLinksProduceAttachments() = runBlocking {
        val links = listOf("https://example.org/a.PDF?download=1", "content://local/x.pdf", "https://a@b/x.pdf")
        val provider = WebDigestTopicBriefingProvider(
            openClient = { Closeable {} },
            execute = { _, _ ->
                JSONObject().put("ok", true).put("results", JSONArray(links.map {
                    JSONObject().put("url", it).put("title", "Report")
                })).toString()
            },
        )
        val media = provider.fetchBriefings(listOf("reports"), 0).single().highlights.flatMap { it.media }
        assertEquals(links.first(), media.single().uri)
        assertEquals(DigestMediaType.ATTACHMENT, media.single().type)
    }

    @Test fun cancellationClosesClientWithoutReturningAnOfflineResult() = runBlocking {
        var closed = false
        val provider = WebDigestTopicBriefingProvider(
            openClient = { Closeable { closed = true } },
            execute = { _, _ -> throw CancellationException("cancelled") },
        )
        val failure = runCatching { provider.fetchBriefings(listOf("topic"), 0) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(closed)
    }
}
