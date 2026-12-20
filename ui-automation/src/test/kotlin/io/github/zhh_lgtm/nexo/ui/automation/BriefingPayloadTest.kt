package io.github.zhh_lgtm.nexo.ui.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BriefingPayloadTest {
    @Test fun parsesGeneratedTopicMediaAndFallback() {
        val topics = parseBriefingTopics("""{"topicBriefings":[{"topic":"新闻","fallbackNote":"离线","items":[{"title":"标题","snippet":"摘要","url":"https://example.com","media":[{"type":"CHART","uri":"content://chart/1","title":"趋势"},{"type":"ATTACHMENT","uri":"artifact-id"}]}]}]}""")
        assertEquals("新闻", topics.single().title)
        assertEquals("离线", topics.single().fallback)
        assertEquals("摘要", topics.single().items.single().snippet)
        assertEquals("content://chart/1", topics.single().items.single().media.first().uri)
        assertEquals("artifact-id", topics.single().items.single().media.last().uri)
        assertTrue(parseBriefingTopics("broken").isEmpty())
    }

    @Test fun countsUseOnlyPositiveDigestFields() {
        assertEquals(listOf("会议" to 3, "进行中" to 1),
            briefingCounts("""{"meetingCount":3,"billCount":0,"travelCount":-1,"activeTasks":1,"unknown":2}"""))
        assertTrue(briefingCounts("{}").isEmpty())
        assertTrue(briefingCounts("invalid").isEmpty())
    }

    @Test fun contentReferencesCannotRelayOtherProvidersOrPrivateFiles() {
        assertTrue(isBriefingShare("content://nexo.files/workspace_share/report.pdf", "nexo"))
        assertFalse(isBriefingShare("content://nexo.files/terminal_workspace/secret", "nexo"))
        assertFalse(isBriefingShare("content://other.files/workspace_share/photo", "nexo"))
        assertFalse(isBriefingShare("content://nexo.files/workspace_share/..%2Fsecret", "nexo"))
    }

    @Test fun linksRequireWebSchemeAndHost() {
        assertTrue(isSafeBriefingWebUrl("https://example.com/report"))
        assertFalse(isSafeBriefingWebUrl("javascript:alert(1)"))
        assertFalse(isSafeBriefingWebUrl("https://user@example.com"))
        assertFalse(isSafeBriefingWebUrl("https:///missing-host"))
    }
    @Test fun removesOnlyTheMatchingGeneratedTopicSection() {
        val payload = """{"topicBriefings":[{"topic":"新闻","items":[{"title":"标题","snippet":"摘要"}]}]}"""
        val body = "前言\n\n### 自定义关注主题（1 项）\n**新闻**\n- 标题：摘要\n\n### 后续\n- 待办"
        assertEquals("前言\n\n### 后续\n- 待办", briefingBodyWithoutDuplicateTopics(body, payload))
        assertEquals(body, briefingBodyWithoutDuplicateTopics(body, "{}"))
        assertEquals("自定义内容", briefingBodyWithoutDuplicateTopics("自定义内容", payload))
    }

}
