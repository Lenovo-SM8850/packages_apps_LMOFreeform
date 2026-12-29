/*
 * SPDX-License-Identifier: Apache-2.0
 */
package com.libremobileos.sidebar.ui.all_app

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AllAppGridViewTest {
    /** Columns in dp for a portrait phone, whose panel has 16 dp of padding on both sides. */
    private fun portraitColumns(width: Int) =
        compactColumns((drawerPanelWidth(width.dp).value - 32).toInt(), 4, 96)

    @Test
    fun cellFollowsTheWindow() {
        assertEquals(COMPACT_CELL, drawerCell(320.dp, 640.dp))
        assertEquals(COMPACT_CELL, drawerCell(360.dp, 800.dp))
        assertEquals(COMPACT_CELL, drawerCell(411.dp, 914.dp))
        assertEquals(SHORT_CELL, drawerCell(640.dp, 320.dp))
        assertEquals(SHORT_CELL, drawerCell(914.dp, 411.dp))
        assertEquals(LARGE_CELL, drawerCell(711.dp, 1138.dp))
        assertEquals(LARGE_CELL, drawerCell(1138.dp, 711.dp))
    }

    @Test
    fun phonesGetAtLeastThreeColumns() {
        assertEquals(3, portraitColumns(320))
        assertEquals(3, portraitColumns(360))
        assertEquals(3, portraitColumns(411))
        assertEquals(5, compactColumns(568, 4, 96))
    }

    @Test
    fun shortRowFitsAboveTheKeyboard() {
        // 320 dp high, 24 dp of status bar, 200 dp of keyboard and 8 dp of padding on both sides.
        assertTrue(SHORT_CELL.minHeight <= (320 - 24 - 200 - 16).dp)
        val row = SHORT_CELL.verticalPadding * 2 + SHORT_CELL.iconSize + SHORT_CELL.labelGap +
            SHORT_CELL.labelLineHeight.value.dp
        assertTrue(row <= SHORT_CELL.minHeight)
    }
}
