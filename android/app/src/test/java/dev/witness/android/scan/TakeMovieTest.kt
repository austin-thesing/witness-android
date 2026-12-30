package dev.witness.android.scan

import org.junit.Assert.*
import org.junit.Test

class TakeMovieTest {
    @Test fun preRollIsRemovedWithoutLosingMicOffsetOrVideoGaps() {
        val origin = 987_654_321_000L
        val clock = MovieTimeline()
        clock.observe(false, origin - 1000)
        assertFalse(clock.audioReady)
        assertNull(clock.relativeUs(origin))
        clock.observe(true, origin)
        assertFalse(clock.audioReady)
        clock.observe(true, origin + 66_666)
        clock.observe(false, origin + 20_333)
        assertTrue(clock.audioReady)
        assertNull(clock.relativeUs(origin - 1000))
        assertEquals(0L, clock.relativeUs(origin))
        assertEquals(20_333L, clock.relativeUs(origin + 20_333))
        assertEquals(66_666L, clock.relativeUs(origin + 66_666))
    }

    @Test fun delayedVideoFormatCanUseAlreadyBufferedAudio() {
        val clock = MovieTimeline()
        clock.observe(false, 102_000)
        clock.observe(true, 100_000)
        assertTrue(clock.audioReady)
        assertEquals(2_000L, clock.relativeUs(102_000))
    }

    @Test fun noAudioIsNeededToAnchorASilentTake() {
        val clock = MovieTimeline()
        clock.observe(true, 0)
        assertEquals(0L, clock.videoStartUs)
        assertEquals(33_333L, clock.relativeUs(33_333))
        assertFalse(clock.audioReady)
    }
}
