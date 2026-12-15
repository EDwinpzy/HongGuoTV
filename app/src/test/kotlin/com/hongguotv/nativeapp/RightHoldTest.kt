package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RightHoldTest {
    /** Tap released before the timer: settles as a +10s seek, never speeds up. */
    @Test fun tapReleasesAsSeek() {
        val hold=RightHold()
        hold.press()
        assertFalse(hold.fastForwarding)
        assertTrue(hold.release())
        assertFalse(hold.pressed)
        assertFalse(hold.fastForwarding)
        assertEquals(1.5f,hold.speed(1.5f),0f)
    }

    /** Hold past the delay: 2x until release, and the release must not seek. */
    @Test fun holdFastForwardsUntilRelease() {
        val hold=RightHold()
        hold.press()
        assertTrue(hold.fire())
        assertTrue(hold.fastForwarding)
        assertEquals(RightHold.SPEED,hold.speed(1f),0f)
        assertFalse(hold.release())
        assertFalse(hold.fastForwarding)
        assertEquals(1f,hold.speed(1f),0f)
    }

    /** A stale timer must not turn a released tap into a hold. */
    @Test fun timerAfterReleaseDoesNothing() {
        val hold=RightHold()
        hold.press()
        hold.release()
        assertFalse(hold.fire())
        assertFalse(hold.fastForwarding)
    }

    /** The timer fires only once per press. */
    @Test fun timerFiresOnlyOnce() {
        val hold=RightHold()
        hold.press()
        assertTrue(hold.fire())
        assertFalse(hold.fire())
        assertTrue(hold.fastForwarding)
    }

    /** Key repeat must not drop an active 2x hold. */
    @Test fun repeatedDownKeepsHold() {
        val hold=RightHold()
        hold.press()
        hold.fire()
        hold.press()
        assertTrue(hold.fastForwarding)
        assertFalse(hold.release())
    }

    /** An episode switch must not cancel a hold that is still down. */
    @Test fun holdSurvivesEpisodeSwitch() {
        val hold=RightHold()
        hold.press()
        hold.fire()
        assertEquals(RightHold.SPEED,hold.speed(1.25f),0f)
        assertTrue(hold.autoAdvances(false))
    }

    /** The next episode keeps 2x while RIGHT is still down, and restores on release. */
    @Test fun nextEpisodeKeepsSpeedUntilRelease() {
        val hold=RightHold()
        hold.press()
        hold.fire()
        assertEquals(RightHold.SPEED,hold.speed(1f),0f)
        assertFalse(hold.release())
        assertEquals(1f,hold.speed(1f),0f)
    }

    /** A hold reaching the end of an episode auto-advances even with the setting off. */
    @Test fun holdAutoAdvancesWithSettingOff() {
        val hold=RightHold()
        hold.press()
        hold.fire()
        assertTrue(hold.autoAdvances(false))
    }

    /** A tap never overrides the auto-next setting. */
    @Test fun tapDoesNotAutoAdvance() {
        val hold=RightHold()
        hold.press()
        assertFalse(hold.autoAdvances(false))
        assertTrue(hold.autoAdvances(true))
    }

    /** After release the hold no longer auto-advances. */
    @Test fun releasedHoldDoesNotAutoAdvance() {
        val hold=RightHold()
        hold.press()
        hold.fire()
        hold.release()
        assertFalse(hold.autoAdvances(false))
    }

    /** Leaving the player drops the gesture without settling a tap. */
    @Test fun cancelDropsGesture() {
        val hold=RightHold()
        hold.press()
        hold.fire()
        hold.cancel()
        assertFalse(hold.pressed)
        assertFalse(hold.fastForwarding)
        assertFalse(hold.release())
        assertEquals(1f,hold.speed(1f),0f)
    }

    /** A pending press that has not fired yet still speeds nothing up. */
    @Test fun pendingPressIsNotFastForwarding() {
        val hold=RightHold()
        hold.press()
        assertEquals(1f,hold.speed(1f),0f)
        assertFalse(hold.fastForwarding)
    }
}
