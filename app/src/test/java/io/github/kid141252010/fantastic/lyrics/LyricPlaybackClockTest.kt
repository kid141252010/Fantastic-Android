package io.github.kid141252010.fantastic.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricPlaybackClockTest {
    @Test
    fun samplesAtSpanStartsNotAtFixedHundredOrFiveHundredMillisecondIntervals() {
        val clock = LyricPlaybackClock()
        clock.reset(longArrayOf(750L, 1_800L))
        clock.sync(0L, true, 0L, discontinuity = true)
        var reads = 0
        val playback = { reads++; 750L }
        for (time in longArrayOf(100L, 500L, 749L)) {
            assertEquals(time, clock.position(time, playback))
            assertFalse(clock.didSynchronize)
        }
        assertEquals(0, reads)
        assertEquals(750L, clock.position(750L, playback))
        assertTrue(clock.didSynchronize)
        assertEquals(751L, clock.position(751L, playback))
        assertFalse(clock.didSynchronize)
        assertEquals(1, reads)
    }

    @Test
    fun leadingLyricsStopAtTheSpanStartWithoutMovingBackwards() {
        val clock = LyricPlaybackClock()
        clock.reset(longArrayOf(1_000L, 2_000L))
        clock.sync(0L, true, 0L, discontinuity = true)
        assertEquals(990L, clock.position(990L) { error("Not a span start") })
        assertEquals(1_000L, clock.position(1_016L) { 800L })
        assertTrue(clock.didSynchronize)
        assertEquals(1_000L, clock.position(1_215L) { error("Still waiting for measured deficit") })
        assertEquals(1_000L, clock.position(1_216L) { 1_000L })
        assertEquals(1_050L, clock.position(1_266L) { error("Not a span start") })
    }

    @Test
    fun aStalledOutputCannotReleaseTheHeldWordUsingOnlyAnEstimatedCatchUp() {
        val clock = LyricPlaybackClock()
        clock.reset(longArrayOf(1_000L, 2_000L))
        clock.sync(0L, true, 0L, discontinuity = true)
        assertEquals(1_000L, clock.position(1_000L) { 800L })
        assertEquals(1_000L, clock.position(1_200L) { 850L })
        assertEquals(1_000L, clock.position(1_349L) { error("Wait another measured deficit") })
        assertEquals(1_000L, clock.position(1_350L) { 1_000L })
        assertEquals(1_001L, clock.position(1_351L) { error("Not a new boundary") })
    }

    @Test
    fun leadingPlaybackSkipsOldSpansAndContinuesAtItsCurrentPosition() {
        val clock = LyricPlaybackClock()
        clock.reset(longArrayOf(1_000L, 1_100L, 1_200L, 2_000L))
        clock.sync(0L, true, 0L, discontinuity = true)
        assertEquals(1_500L, clock.position(1_000L) { 1_500L })
        assertEquals(1_600L, clock.position(1_100L) { error("Do not replay skipped spans") })
        assertEquals(2_100L, clock.position(1_500L) { 2_100L })
    }

    @Test
    fun delayedFramesCheckTheFirstCrossedSpanBeforeAdvancingFurther() {
        val clock = LyricPlaybackClock()
        clock.reset(longArrayOf(1_000L, 2_000L, 3_000L))
        clock.sync(0L, true, 0L, discontinuity = true)
        assertEquals(900L, clock.position(900L) { error("Not a span start") })
        assertEquals(1_000L, clock.position(5_000L) { 950L })
        assertEquals(1_000L, clock.position(5_049L) { error("Held at first crossed span") })
    }

    @Test
    fun pauseFreezesAndResumeDoesNotSampleBetweenSpanStarts() {
        val clock = LyricPlaybackClock()
        clock.reset(longArrayOf(1_000L, 2_000L))
        clock.sync(0L, true, 0L, discontinuity = true)
        assertEquals(500L, clock.position(500L) { error("No span start") })
        clock.sync(450L, false, 500L, discontinuity = false)
        assertEquals(500L, clock.position(5_000L) { error("Paused") })
        clock.sync(450L, true, 5_000L, discontinuity = false)
        assertEquals(549L, clock.position(5_049L) { error("Resume is not a span start") })
        assertEquals(550L, clock.position(5_050L) { error("Still before span start") })
        assertEquals(1_000L, clock.position(5_500L) { 900L })
    }

    @Test
    fun resumeFastForwardsWhenPlaybackHasMovedAheadWhilePaused() {
        val clock = LyricPlaybackClock()
        clock.reset(longArrayOf(1_000L, 2_000L, 3_000L))
        clock.sync(0L, true, 0L, discontinuity = true)
        assertEquals(400L, clock.position(400L) { error("No span start") })
        clock.sync(400L, false, 400L, discontinuity = false)
        clock.sync(2_500L, true, 5_000L, discontinuity = false)
        assertEquals(2_500L, clock.position(5_000L) { error("Resume is already sampled") })
        assertEquals(3_100L, clock.position(5_500L) { 3_100L })
    }

    @Test
    fun pausingWhileAheadKeepsTheWordHeldUntilPlaybackResumes() {
        val clock = LyricPlaybackClock()
        clock.reset(longArrayOf(1_000L, 2_000L))
        clock.sync(0L, true, 0L, discontinuity = true)
        assertEquals(1_000L, clock.position(1_000L) { 800L })
        clock.sync(800L, false, 1_000L, discontinuity = false)
        assertEquals(1_000L, clock.position(5_000L) { error("Paused at held span") })
        clock.sync(800L, true, 5_000L, discontinuity = false)
        assertEquals(1_000L, clock.position(5_199L) { error("Resume preserves measured deficit") })
        assertEquals(1_000L, clock.position(5_200L) { 1_000L })
        assertEquals(1_001L, clock.position(5_201L) { error("Catch-up continues") })
    }

    @Test
    fun explicitBackwardSeekClearsTheHoldAndRearmsEarlierSpans() {
        val clock = LyricPlaybackClock()
        clock.reset(longArrayOf(1_000L, 2_000L))
        clock.sync(1_500L, true, 0L, discontinuity = true)
        assertEquals(2_000L, clock.position(500L) { 1_800L })
        clock.sync(500L, true, 500L, discontinuity = true)
        assertEquals(500L, clock.position(500L) { error("Seek is already sampled") })
        assertEquals(1_050L, clock.position(1_000L) { 1_050L })
        assertTrue(clock.didSynchronize)
    }

    @Test
    fun replacingTheSongDiscardsItsSpansAndWaitingState() {
        val clock = LyricPlaybackClock()
        clock.reset(longArrayOf(100L))
        clock.sync(0L, true, 0L, discontinuity = true)
        assertEquals(100L, clock.position(100L) { 0L })
        clock.reset(longArrayOf(2_000L))
        assertEquals(0L, clock.position(500L) { error("No anchor yet") })
        clock.sync(0L, true, 500L, discontinuity = false)
        assertEquals(100L, clock.position(600L) { error("Old span must not survive") })
        assertEquals(2_100L, clock.position(2_500L) { 2_100L })
    }

    @Test
    fun songsWithoutTimedSpansHaveNoPeriodicSampling() {
        val clock = LyricPlaybackClock()
        clock.sync(2_000L, true, 0L, discontinuity = true)
        assertEquals(2_500L, clock.position(500L) { error("No timed spans") })
        assertEquals(12_000L, clock.position(10_000L) { error("No timed spans") })
    }
}
