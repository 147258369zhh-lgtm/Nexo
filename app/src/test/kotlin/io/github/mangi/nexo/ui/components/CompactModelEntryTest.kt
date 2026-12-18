package io.github.mangi.nexo.ui.components

import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.model.AgentModelOptionUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CompactModelEntryTest {
    private val option = AgentModelOptionUi(
        id = "m", providerId = "magpie", providerName = "喜鹊", providerSourceType = "magpie",
        modelId = "deepseek", displayName = "DeepSeek", contextWindow = null,
    )

    @Test fun bothWorkBuddyRoutesOverrideTheModelBrandOnlyInTheCompactEntry() {
        for (id in listOf("workbuddy", "workbuddy-ai")) {
            val named = option.copy(upstreamProviderId = id, upstreamProviderName = "自定义账号 · 主号")
            assertEquals(R.drawable.brand_logo_workbuddy, named.compactWorkBuddyLogo())
            assertEquals("自定义账号 · 主号", named.upstreamProviderName)
            assertEquals(R.drawable.brand_logo_workbuddy, option.copy(modelId = "$id@pin/deepseek").compactWorkBuddyLogo())
            assertEquals(R.drawable.brand_logo_workbuddy, option.copy(providerId = id).compactWorkBuddyLogo())
        }
    }

    @Test fun namesWithAccountPinsAreRecognizedButUnrelatedBrandsAndModelsAreUnaffected() {
        for (label in listOf("WorkBuddy 国内 · 主号", "WorkBuddy 国际版", "WORKBUDDY-AI")) {
            assertEquals(R.drawable.brand_logo_workbuddy, option.copy(upstreamProviderName = label).compactWorkBuddyLogo())
        }
        assertNull(option.compactWorkBuddyLogo())
        assertNull(option.copy(modelId = "other/workbuddy", upstreamProviderName = "CodeBuddy").compactWorkBuddyLogo())
        assertNull(option.copy(modelId = "workbuddy-clone/deepseek", upstreamProviderName = "WorkBuddy clone").compactWorkBuddyLogo())
    }
}
