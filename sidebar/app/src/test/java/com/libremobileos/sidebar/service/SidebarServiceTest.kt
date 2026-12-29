/*
 * SPDX-License-Identifier: Apache-2.0
 */
package com.libremobileos.sidebar.service

import org.junit.Assert.assertEquals
import org.junit.Test

class SidebarServiceTest {
    @Test
    fun fittingBarKeepsLengthAndPosition() {
        assertEquals(SidelineSpan(200, -100), fitSideline(200, -100, 1000, 80, 40))
    }

    @Test
    fun positionStopsAtTheInsets() {
        assertEquals(SidelineSpan(200, -320), fitSideline(200, -900, 1000, 80, 40))
        assertEquals(SidelineSpan(200, 360), fitSideline(200, 900, 1000, 80, 40))
    }

    @Test
    fun barLongerThanTheScreenIsShortened() {
        assertEquals(SidelineSpan(320, 0), fitSideline(500, -100, 320, 0, 0))
        assertEquals(SidelineSpan(240, 40), fitSideline(500, -100, 320, 80, 0))
    }

    @Test
    fun roundingLeavesNoRange() {
        assertEquals(SidelineSpan(320, 0), fitSideline(500, 50, 321, 1, 0))
    }

    @Test
    fun noUsableHeight() {
        assertEquals(SidelineSpan(0, 50), fitSideline(500, 0, 100, 120, 20))
    }

    @Test
    fun panelHeightStaysBetweenTheBars() {
        // 640x320 dp: 280 dp of panel and shadow in a frame that ends at the 24 dp gesture bar.
        assertEquals(SidelineSpan(272, 12), fitSideline(280, 0, 296, 24, 0))
        // 320x640 and 711x1138 dp portrait keep their place.
        assertEquals(SidelineSpan(237, -106), fitSideline(237, -106, 616, 24, 0))
        assertEquals(SidelineSpan(403, -189), fitSideline(403, -189, 1114, 24, 0))
    }

    @Test
    fun hiddenBarKeepsOnlyItsOutermostStrip() {
        // Portrait: the last 30 px of the bar are past the screen edge.
        assertEquals(RevealStrip(50, 70), revealStrip(1010, 100, 1080, 20, onRight = true))
        assertEquals(RevealStrip(30, 50), revealStrip(-30, 100, 1080, 20, onRight = false))
        // Landscape: the bar is inside the screen.
        assertEquals(RevealStrip(80, 100), revealStrip(2300, 100, 2400, 20, onRight = true))
        assertEquals(RevealStrip(0, 20), revealStrip(0, 100, 2400, 20, onRight = false))
    }

    @Test
    fun narrowBarIsNotWidenedWhenHidden() {
        assertEquals(RevealStrip(0, 15), revealStrip(1065, 20, 1080, 20, onRight = true))
    }
}
