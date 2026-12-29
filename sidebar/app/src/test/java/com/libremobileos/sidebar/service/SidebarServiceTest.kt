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
}
