package io.github.mangi.nexo.agent.memory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class EpisodicNotificationSourceTest {
    @Test
    fun filtersSystemOtpAndOutOfWindowBeforeBuildingSignals() = runBlocking {
        val requests = mutableListOf<Pair<Int, Int>>()
        val source = EpisodicNotificationSource(
            search = { age, limit ->
                requests += age to limit
                """{"items":[
                    {"posted_at":99,"package_name":"outside","text":"old"},
                    {"posted_at":100,"package_name":"android","text":"system"},
                    {"posted_at":120,"package_name":"io.github.mangi.nexo","text":"self"},
                    {"posted_at":140,"package_name":"io.github.zhh_lgtm.nexo","text":"self"},
                    {"posted_at":150,"package_name":"test","sub_text":"OTP"},
                    {"posted_at":200,"package_name":"test","text":" message ","sub_text":"pair"},
                    {"posted_at":201,"package_name":"outside","text":"new"}
                ]}"""
            },
            isOtp = { _, _, sub -> sub == "OTP" },
            clock = { 200L * 3_600_000L },
        )
        val signal = source.collect(100, 200).single()
        assertEquals(listOf(168 to 60), requests)
        assertEquals("test", signal.title)
        assertEquals("message pair", signal.text)
        assertEquals(200L, signal.timestampMs)
    }
}
