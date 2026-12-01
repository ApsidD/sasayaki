package com.sasayaki.service

import com.sasayaki.service.bubble.releasedPastEdge
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleStashTest {
    private val width = 200
    private val screen = 1080

    @Test
    fun `a bubble released on screen docks`() {
        listOf(0, 24, 440, screen - width, screen - width + 40, -40).forEach {
            assertFalse("x=$it", releasedPastEdge(it, width, screen))
        }
    }

    @Test
    fun `a bubble pushed well past either edge is stashed`() {
        listOf(-61, -150, screen - width + 61, screen).forEach {
            assertTrue("x=$it", releasedPastEdge(it, width, screen))
        }
    }

    @Test
    fun `a stashed bubble nudged a little stays stashed and pulled out docks again`() {
        val stashedLeft = 84 - width // only 84 px left on screen
        assertTrue(releasedPastEdge(stashedLeft + 30, width, screen))
        assertFalse(releasedPastEdge(stashedLeft + 90, width, screen))
    }

    @Test
    fun `the threshold is thirty percent of the width on both sides`() {
        assertFalse(releasedPastEdge(-60, width, screen))
        assertTrue(releasedPastEdge(-61, width, screen))
        assertFalse(releasedPastEdge(screen - width + 60, width, screen))
        assertTrue(releasedPastEdge(screen - width + 61, width, screen))
    }

    @Test
    fun `a side navigation bar moves the edge inwards`() {
        val bar = 144
        // Resting stashed beside the bar: 84 px showing past it.
        val stashedRight = screen - bar - 84
        assertTrue(releasedPastEdge(stashedRight, width, screen, endInset = bar))
        assertTrue(releasedPastEdge(stashedRight - 30, width, screen, endInset = bar))
        assertFalse(releasedPastEdge(screen - bar - width, width, screen, endInset = bar))
        val stashedLeft = bar + 84 - width
        assertTrue(releasedPastEdge(stashedLeft, width, screen, startInset = bar))
        assertFalse(releasedPastEdge(bar, width, screen, startInset = bar))
    }
}
