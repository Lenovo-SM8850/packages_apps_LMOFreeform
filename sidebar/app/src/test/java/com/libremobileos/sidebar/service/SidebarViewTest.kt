/*
 * SPDX-License-Identifier: Apache-2.0
 */
package com.libremobileos.sidebar.service

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SidebarViewTest {
    private val pending = mutableListOf<Runnable>()
    private val opened = mutableListOf<String>()
    private val hover = DragHover<String>(
        schedule = { pending.add(it) },
        unschedule = { pending.remove(it) },
        onDwell = { opened.add(it) },
    )

    private fun elapse() {
        val due = pending.toList()
        pending.clear()
        due.forEach { it.run() }
    }

    /** All in dp, with the panel's 12 dp shadow on both sides. */
    private fun fit(width: Int, columns: Int = 1, icon: Int = 40, padding: Int = 7) =
        fitPanel(columns, width - 24, 280, 232) { iconColumnsWidth(it, icon, padding, 4) }

    private fun windowWidth(fit: PanelFit, icon: Int = 40, padding: Int = 7) =
        24 + iconColumnsWidth(fit.sheetColumns, icon, padding, 4) + fit.sheetWidth

    @Test
    fun clipboardSheetFitsBesideThePanel() {
        assertEquals(PanelFit(1, 1, 234), fit(320))
        assertEquals(PanelFit(1, 1, 274), fit(360))
        // Unchanged where there is room: 411 dp, landscape phones and 711 dp.
        for (width in listOf(411, 592, 711)) assertEquals(PanelFit(1, 1, 280), fit(width))
        assertEquals(PanelFit(3, 3, 280), fit(711, columns = 3, icon = 80, padding = 20))
    }

    @Test
    fun panelGivesUpColumnsBeforeItPassesTheScreen() {
        assertEquals(PanelFit(3, 1, 234), fit(320, columns = 3))
        val largest = fit(320, columns = 3, icon = 80, padding = 20)
        assertEquals(PanelFit(2, 1, 168), largest)
        assertEquals(320, windowWidth(largest, icon = 80, padding = 20))
        for (width in listOf(320, 360, 411, 592, 711)) {
            for (columns in 1..3) assertTrue(windowWidth(fit(width, columns)) <= width)
        }
    }

    @Test
    fun clipboardActionsWrapWhenFourTargetsDoNotFit() {
        assertEquals(4, clipboardActionsPerRow(280.dp))
        assertEquals(4, clipboardActionsPerRow(234.dp))
        assertEquals(2, clipboardActionsPerRow(168.dp))
    }

    @Test
    fun restingOnATargetOpensItOnce() {
        hover.moveTo("a")
        hover.moveTo("a")
        assertEquals(1, pending.size)
        elapse()
        hover.moveTo("a")
        assertTrue(pending.isEmpty())
        assertEquals(listOf("a"), opened)
        assertTrue(hover.isOn("a"))
    }

    @Test
    fun movingToAnotherTargetRestartsTheWait() {
        hover.moveTo("a")
        hover.moveTo("b")
        assertEquals(1, pending.size)
        elapse()
        assertEquals(listOf("b"), opened)
        assertFalse(hover.isOn("a"))
    }

    @Test
    fun leavingTheTargetCancels() {
        hover.moveTo("a")
        hover.moveTo(null)
        assertTrue(pending.isEmpty())
        assertFalse(hover.isOn("a"))
    }

    @Test
    fun cancelStopsTheWaitAndAllowsANewOne() {
        hover.moveTo("a")
        hover.cancel()
        assertTrue(pending.isEmpty())
        hover.moveTo("a")
        elapse()
        assertEquals(listOf("a"), opened)
    }
}
