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
}
