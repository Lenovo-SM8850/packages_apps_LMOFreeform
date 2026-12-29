/*
 * SPDX-License-Identifier: Apache-2.0
 */
package com.libremobileos.sidebar.service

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
