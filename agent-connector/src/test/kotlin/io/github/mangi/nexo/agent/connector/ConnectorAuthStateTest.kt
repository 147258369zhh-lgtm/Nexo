package io.github.mangi.nexo.agent.connector

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectorAuthStateTest {
    @Test
    fun cloudDriveAuthStateHandlesConnectedExpiredRefreshAndMalformed() {
        val now = 1_700_000_000_000L
        assertEquals(
            ConnectorServiceAuthState.DISCONNECTED,
            resolveCloudDriveAuthState(null, is115 = true, nowEpochMs = now),
        )
        val valid123 = JSONObject().put("token", "abc").put("expires", now + 60_000L).toString()
        assertEquals(
            ConnectorServiceAuthState.CONNECTED,
            resolveCloudDriveAuthState(valid123, is115 = false, nowEpochMs = now),
        )
        val expired123 = JSONObject().put("token", "abc").put("expires", now - 60_000L).toString()
        assertEquals(
            ConnectorServiceAuthState.NEEDS_REAUTH,
            resolveCloudDriveAuthState(expired123, is115 = false, nowEpochMs = now),
        )
        val expired115WithRefresh = JSONObject()
            .put("token", "abc")
            .put("expires", now - 60_000L)
            .put("refresh", "refresh-token-valid")
            .toString()
        assertEquals(
            ConnectorServiceAuthState.CONNECTED,
            resolveCloudDriveAuthState(expired115WithRefresh, is115 = true, nowEpochMs = now),
        )
        assertEquals(
            ConnectorServiceAuthState.NEEDS_REAUTH,
            resolveCloudDriveAuthState("{not-json", is115 = true, nowEpochMs = now),
        )
    }

    @Test
    fun mailAuthStateDetectsConnectedDisconnectedAndOutlookReauth() {
        assertEquals(
            ConnectorServiceAuthState.DISCONNECTED,
            resolveMailAuthState("qq_mail", account = null).state,
        )
        val qq = MailAccountStatus("user@qq.com", MailLogin.CODE)
        val qqStatus = resolveMailAuthState("qq_mail", account = qq)
        assertEquals(ConnectorServiceAuthState.CONNECTED, qqStatus.state)
        assertEquals("user@qq.com", qqStatus.detail)

        val outlookNoClient = MailAccountStatus("u@outlook.com", MailLogin.APP_PASSWORD, outlookClientId = null)
        assertEquals(
            ConnectorServiceAuthState.NEEDS_REAUTH,
            resolveMailAuthState("outlook_mail", account = outlookNoClient).state,
        )
        assertEquals(
            ConnectorServiceAuthState.NEEDS_REAUTH,
            resolveMailAuthState("qq_mail", account = null, readFailed = true).state,
        )
    }

    @Test
    fun onlyCredentialReadFailuresShowTheErrorDetail() {
        assertEquals(true, resolveMailAuthState("qq_mail", null, readFailed = true).readFailed)
        assertEquals(false, resolveMailAuthState("qq_mail", null).readFailed)
    }
}
