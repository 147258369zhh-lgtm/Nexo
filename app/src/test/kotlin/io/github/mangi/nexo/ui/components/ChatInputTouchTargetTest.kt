package io.github.mangi.nexo.ui.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatInputTouchTargetTest {
    @Test
    fun sharedComposerActionsMeetTheFortyEightDpAccessibilityTarget() {
        assertTrue("Composer action targets must be at least 48 dp", ChatInputActionSize.value >= 48f)
    }

    @Test
    fun chatComposerPopupsStayCompact() {
        assertTrue("ChatInputPopupWidth should be in 180..208dp", ChatInputPopupWidth.value in 180f..208f)
        assertTrue("ComposerControlPopupWidth should be in 180..268dp", ComposerControlPopupWidth.value in 180f..268f)
        assertTrue("ComposerAttachmentPopupWidth should be in 180..208dp", ComposerAttachmentPopupWidth.value in 180f..208f)
    }

    @Test
    fun questionRailRestingHitZoneOnlyAcceptsCompactPillHandle() {
        val boxWidth = 144f // 48dp at 3x
        val boxHeight = 636f // 212dp at 3x
        val hitWidth = 72f // 24dp at 3x
        val hitHalfH = 114f // 38dp at 3x

        // Center of resting pill handle -> accepted
        assertTrue(isWithinQuestionRailRestingHandle(120f, 318f, boxWidth, boxHeight, hitWidth, hitHalfH))
        // Left half of the 48dp box -> rejected so normal right-thumb vertical drags pass to LazyColumn
        assertFalse(isWithinQuestionRailRestingHandle(40f, 318f, boxWidth, boxHeight, hitWidth, hitHalfH))
        // Upper and lower regions outside the resting pill -> rejected so bottom-to-top drags pass to LazyColumn
        assertFalse(isWithinQuestionRailRestingHandle(120f, 60f, boxWidth, boxHeight, hitWidth, hitHalfH))
        assertFalse(isWithinQuestionRailRestingHandle(120f, 560f, boxWidth, boxHeight, hitWidth, hitHalfH))
    }
}
