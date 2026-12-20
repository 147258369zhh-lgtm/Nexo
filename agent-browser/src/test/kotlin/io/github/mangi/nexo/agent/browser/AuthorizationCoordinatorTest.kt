package io.github.mangi.nexo.agent.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AuthorizationCoordinatorTest {
    @Test
    fun profileIsAssignedBeforeObtainingItsCookieManager() {
        val calls = mutableListOf<String>()
        val manager = AuthorizationCoordinator.assignCookieAccount(
            "account-a",
            { calls.add("process") },
            { calls.add(it) },
            { calls.add("cookies"); "profile-cookies" },
        )
        assertEquals(listOf("process", "account-a", "cookies"), calls)
        assertEquals("profile-cookies", manager)
        assertThrows(IllegalStateException::class.java) {
            AuthorizationCoordinator.assignCookieAccount("account-b", {}, { error("unsupported") }, { calls.add("unexpected") })
        }
        assertEquals(listOf("process", "account-a", "cookies"), calls)
    }

    @Test
    fun pluginLoginRequiresIsolatedProcess() {
        AuthorizationCoordinator.requirePluginLoginProcess("io.github.zhh_lgtm.nexo:plugin_login")
        assertThrows(IllegalStateException::class.java) {
            AuthorizationCoordinator.requirePluginLoginProcess("io.github.zhh_lgtm.nexo")
        }
        assertThrows(IllegalStateException::class.java) {
            AuthorizationCoordinator.requirePluginLoginProcess("io.github.zhh_lgtm.nexo:plugin_login_extra")
        }
    }
}
