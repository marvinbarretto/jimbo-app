package dev.marvinbarretto.jimbo.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NowPlayingGateTest {
    @Test fun blankOrMissingTitleIsNotRecorded() {
        val gate = NowPlayingGate()
        assertFalse(gate.shouldRecord("com.audible.application", null, null, null))
        assertFalse(gate.shouldRecord("com.audible.application", "  ", "x", "y"))
    }

    @Test fun firstTitleIsRecordedAndARepeatIsNot() {
        val gate = NowPlayingGate()
        assertTrue(gate.shouldRecord("com.audible.application", "Chapter 1", "Viet Thanh Nguyen", "The Sympathizer"))
        assertFalse(gate.shouldRecord("com.audible.application", "Chapter 1", "Viet Thanh Nguyen", "The Sympathizer"))
    }

    @Test fun aNewChapterOrTrackIsRecorded() {
        val gate = NowPlayingGate()
        gate.shouldRecord("com.audible.application", "Chapter 1", "A", "Book")
        assertTrue(gate.shouldRecord("com.audible.application", "Chapter 2", "A", "Book"))
    }

    @Test fun packagesDoNotShareMemory() {
        val gate = NowPlayingGate()
        gate.shouldRecord("com.spotify.music", "Song", "Band", "Album")
        assertTrue(gate.shouldRecord("com.audible.application", "Song", "Band", "Album"))
    }

    @Test fun playingTheSameThingAgainAfterTheSessionEndsIsRecordedAgain() {
        val gate = NowPlayingGate()
        gate.shouldRecord("com.audible.application", "Chapter 1", "A", "Book")
        gate.forget("com.audible.application")
        assertTrue(gate.shouldRecord("com.audible.application", "Chapter 1", "A", "Book"))
    }

    @Test fun firstNonBlankSkipsEmptyAndBlankValues() {
        assertEquals("The Sympathizer", firstNonBlank(null, "", "  ", "The Sympathizer", "other"))
        assertNull(firstNonBlank(null, " "))
    }
}
