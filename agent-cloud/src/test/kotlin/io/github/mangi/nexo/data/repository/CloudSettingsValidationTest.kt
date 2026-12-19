package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.CloudToolsSettings
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CloudSettingsValidationTest {
    @Test fun draftRejectsInvalidEndpointWorkspaceRegionModelAndRoute() {
        val initial = CloudToolsSettings()
        validateCloudSettings(initial)
        fun rejects(issue: CloudSettingsIssue, draft: CloudToolsSettings) {
            assertEquals(issue, assertThrows(CloudSettingsValidationFailure::class.java) {
                validateCloudSettings(draft)
            }.issue)
        }
        rejects(CloudSettingsIssue.ENDPOINT, initial.copy(baidu = initial.baidu.copy(baseUrl = "https://example.org/path")))
        rejects(CloudSettingsIssue.ENDPOINT, initial.copy(deepSeek = initial.deepSeek.copy(baseUrl = "http://example.org")))
        rejects(CloudSettingsIssue.WORKSPACE, initial.copy(bailian = initial.bailian.copy(workspaceId = "-bad")))
        rejects(CloudSettingsIssue.REGION, initial.copy(tencent = initial.tencent.copy(region = "1")))
        rejects(CloudSettingsIssue.MODEL, initial.copy(deepSeek = initial.deepSeek.copy(model = "")))
        rejects(CloudSettingsIssue.BIZ_TYPE, initial.copy(tencent = initial.tencent.copy(bizType = "a".repeat(129))))
        val (key, route) = initial.routes.entries.first()
        rejects(CloudSettingsIssue.LIMITS, initial.copy(routes = mapOf(key to route.copy(maxFileMiB = 101))))
        rejects(CloudSettingsIssue.ROUTE, initial.copy(routes = mapOf(key to route.copy(backup = "missing"))))
    }

    @Test fun credentialsKeepProviderFieldOrderAndRejectLineBreaks() {
        val value = CloudToolsCredentials(baiduApiKey = "key", baiduSecretKey = "secret")
        validateCloudCredentials(value)
        assertEquals(listOf("key", "secret"), providerCredential(value, "baidu"))
        assertEquals(CloudSettingsIssue.CREDENTIALS, assertThrows(CloudSettingsValidationFailure::class.java) {
            validateCloudCredentials(value.copy(tencentSecretKey = "x\ny"))
        }.issue)
    }
}
