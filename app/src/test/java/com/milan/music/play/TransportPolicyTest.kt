package com.milan.music.play

import org.junit.Assert.assertEquals
import org.junit.Test

class TransportPolicyTest {

    @Test
    fun `next inside the queue moves forward`() {
        assertEquals(NextMove.NEXT, nextMove(hasNext = true, itemCount = 4))
    }

    @Test
    fun `next at the end wraps to the first item`() {
        assertEquals(NextMove.WRAP_TO_FIRST, nextMove(hasNext = false, itemCount = 4))
    }

    @Test
    fun `next with an empty queue does nothing`() {
        assertEquals(NextMove.NONE, nextMove(hasNext = false, itemCount = 0))
    }

    @Test
    fun `previous past the restart window restarts the current track`() {
        assertEquals(
            PreviousMove.RESTART_CURRENT,
            previousMove(positionMs = RESTART_WINDOW_MS + 1, hasPrevious = true),
        )
    }

    @Test
    fun `previous exactly on the window still moves to the previous track`() {
        assertEquals(
            PreviousMove.PREVIOUS_ITEM,
            previousMove(positionMs = RESTART_WINDOW_MS, hasPrevious = true),
        )
    }

    @Test
    fun `previous early in the track moves back`() {
        assertEquals(PreviousMove.PREVIOUS_ITEM, previousMove(positionMs = 120, hasPrevious = true))
    }

    @Test
    fun `previous with no earlier track restarts`() {
        assertEquals(PreviousMove.RESTART_CURRENT, previousMove(positionMs = 120, hasPrevious = false))
    }

    @Test
    fun `previous with a negative position restarts safely`() {
        assertEquals(
            PreviousMove.RESTART_CURRENT,
            previousMove(positionMs = -1, hasPrevious = false),
        )
    }

    @Test
    fun `cover swipe never restarts the current track`() {
        assertEquals(PreviousMove.PREVIOUS_ITEM, skipPreviousMove(hasPrevious = true))
    }

    @Test
    fun `cover swipe at the queue start falls back to a restart`() {
        assertEquals(PreviousMove.RESTART_CURRENT, skipPreviousMove(hasPrevious = false))
    }

    @Test
    fun `custom restart windows are respected`() {
        assertEquals(
            PreviousMove.PREVIOUS_ITEM,
            previousMove(positionMs = 900, hasPrevious = true, restartWindowMs = 1_000),
        )
        assertEquals(
            PreviousMove.RESTART_CURRENT,
            previousMove(positionMs = 1_100, hasPrevious = true, restartWindowMs = 1_000),
        )
    }
}
