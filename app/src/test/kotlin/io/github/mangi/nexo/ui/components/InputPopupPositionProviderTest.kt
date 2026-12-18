package io.github.mangi.nexo.ui.components

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Test
import top.yukonga.miuix.kmp.basic.PopupPositionProvider

class InputPopupPositionProviderTest {
    @Test fun sessionPopupFollowsPhysicalLeftControlAndRemainsAboveTheComposer() {
        for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            val result = InputPopupPositionProvider(inputContainerTopPxProvider = { 950 }, anchorLeftPx = 86)
                .calculatePosition(
                    anchorBounds = IntRect(820, 960, 910, 1020),
                    windowBounds = IntRect(30, 72, 1080, 1850),
                    layoutDirection = direction, popupContentSize = IntSize(540, 402),
                    popupMargin = IntRect(14, 20, 14, 20), alignment = PopupPositionProvider.Align.TopStart,
                )
            assertEquals(86, result.x)
            assertEquals(528, result.y)
        }
    }

    @Test fun sessionPopupKeepsTheSystemMarginWhenTheLeftEdgeIsTooClose() {
        val result = InputPopupPositionProvider(inputContainerTopPxProvider = { 590 }, anchorLeftPx = 12)
            .calculatePosition(
                anchorBounds = IntRect(12, 590, 150, 620),
                windowBounds = IntRect(0, 25, 280, 800),
                layoutDirection = LayoutDirection.Ltr, popupContentSize = IntSize(188, 332),
                popupMargin = IntRect(14, 10, 14, 10), alignment = PopupPositionProvider.Align.TopStart,
            )
        assertEquals(14, result.x)
        assertEquals(248, result.y)
    }

    @Test
    fun calculatePosition_alignsToWindowEndAboveInputContainer() {
        val result = InputPopupPositionProvider(
            inputContainerTopPx = 1_800,
            windowHorizontalInsetPx = 40,
        ).calculatePosition(
            anchorBounds = IntRect(left = 400, top = 1_850, right = 500, bottom = 1_900),
            windowBounds = IntRect(left = 0, top = 72, right = 1_080, bottom = 2_200),
            layoutDirection = LayoutDirection.Ltr,
            popupContentSize = IntSize(width = 300, height = 600),
            popupMargin = IntRect(left = 0, top = 24, right = 0, bottom = 24),
            alignment = PopupPositionProvider.Align.TopEnd,
        )

        assertEquals(740, result.x)
        assertEquals(1_176, result.y)
    }

    @Test
    fun calculatePosition_clampsToSafeWindowBounds() {
        val result = InputPopupPositionProvider(inputContainerTopPx = 300).calculatePosition(
            anchorBounds = IntRect(left = 80, top = 320, right = 160, bottom = 360),
            windowBounds = IntRect(left = 24, top = 72, right = 1_056, bottom = 2_200),
            layoutDirection = LayoutDirection.Ltr,
            popupContentSize = IntSize(width = 400, height = 500),
            popupMargin = IntRect(left = 0, top = 24, right = 0, bottom = 24),
            alignment = PopupPositionProvider.Align.TopEnd,
        )

        assertEquals(24, result.x)
        assertEquals(96, result.y)
    }

    @Test
    fun composerPopupAnchorState_tracksLatestAnchorTopPx() {
        val anchorState = ComposerPopupAnchorState()
        assertEquals(0, anchorState.rawTopPx)
        assertEquals(0, anchorState.observeTopPx())

        anchorState.update(1_240)
        assertEquals(1_240, anchorState.rawTopPx)
        assertEquals(1_240, anchorState.observeTopPx())

        // Simulates IME hiding while popup is mounted: anchor moves downward.
        anchorState.update(2_080)
        assertEquals(2_080, anchorState.rawTopPx)
        assertEquals(2_080, anchorState.observeTopPx())

        val result = InputPopupPositionProvider(anchorState::observeTopPx).calculatePosition(
            anchorBounds = IntRect(left = 40, top = 2_100, right = 120, bottom = 2_180),
            windowBounds = IntRect(left = 0, top = 72, right = 1_080, bottom = 2_200),
            layoutDirection = LayoutDirection.Ltr,
            popupContentSize = IntSize(width = 300, height = 400),
            popupMargin = IntRect(left = 0, top = 24, right = 0, bottom = 24),
            alignment = PopupPositionProvider.Align.TopStart,
        )
        assertEquals(1_656, result.y)
    }
}
