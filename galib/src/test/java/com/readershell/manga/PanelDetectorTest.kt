package com.readershell.manga

import org.junit.Assert.assertEquals
import org.junit.Test

class PanelDetectorTest {
    @Test
    fun readingOrderUsesTopToBottomBandsAndRightToLeftWithinBand() {
        val topLeft = PanelBox(0.05f, 0.05f, 0.45f, 0.45f)
        val topRight = PanelBox(0.55f, 0.05f, 0.95f, 0.45f)
        val bottom = PanelBox(0.10f, 0.55f, 0.90f, 0.95f)

        assertEquals(
            listOf(topRight, topLeft, bottom),
            PanelDetector.readingOrder(listOf(bottom, topLeft, topRight)),
        )
    }

    @Test
    fun readingOrderPicksTheRightmostTopPanelWhenNoCleanSeparatorExists() {
        val left = PanelBox(0.05f, 0.02f, 0.58f, 0.70f)
        val right = PanelBox(0.42f, 0.04f, 0.95f, 0.55f)
        val low = PanelBox(0.20f, 0.48f, 0.82f, 0.96f)

        assertEquals(
            right,
            PanelDetector.readingOrder(listOf(left, low, right)).first(),
        )
    }
}
