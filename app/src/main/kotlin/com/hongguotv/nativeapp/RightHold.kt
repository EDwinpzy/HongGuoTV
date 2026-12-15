// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/**
 * State of the "hold RIGHT" gesture in the normal player: a short tap seeks +10s,
 * holding past [DELAY_MS] turns into 2x playback until the key is released.
 *
 * The state deliberately survives episode switches: while RIGHT is still down the
 * next episode keeps fast-forwarding, so nothing may cancel it on a switch — only
 * a real release, leaving the player, a dialog, a failure or backgrounding does.
 *
 * Pure Kotlin (no Android types) so the rules are unit-testable on the JVM.
 */
internal class RightHold {
    /** RIGHT is physically down (between ACTION_DOWN and ACTION_UP). */
    var pressed: Boolean = false
        private set
    /** The hold timer fired: the press became a fast-forward instead of a tap. */
    var consumed: Boolean = false
        private set

    /** 2x fast-forward is active and must be kept until the key is released. */
    val fastForwarding: Boolean get() = pressed && consumed

    /**
     * ACTION_DOWN. A repeated DOWN while already fast-forwarding keeps the current
     * hold, so a remote that re-sends the press cannot drop 2x and leave the player
     * at 2x with nothing to restore it.
     */
    fun press() {
        if (pressed && consumed) return
        pressed = true
        consumed = false
    }

    /** The hold timer fired. False when this press is no longer a fresh hold. */
    fun fire(): Boolean {
        if (!pressed || consumed) return false
        consumed = true
        return true
    }

    /** ACTION_UP. True when the press must settle as a tap (+10s seek). */
    fun release(): Boolean {
        val tap = pressed && !consumed
        pressed = false
        consumed = false
        return tap
    }

    /** Drop the gesture without settling it (left the player, dialog, failure). */
    fun cancel() {
        pressed = false
        consumed = false
    }

    /** Playback speed to apply to the episode on screen. */
    fun speed(setting: Float): Float = if (fastForwarding) SPEED else setting

    /**
     * Episode/season auto-advance: the setting, or while RIGHT is still held down —
     * a fast-forward that reaches the end of an episode keeps going into the next.
     * A press that has not turned into a hold yet is still a tap, so it never
     * overrides the setting.
     */
    fun autoAdvances(setting: Boolean): Boolean = setting || fastForwarding

    companion object {
        const val DELAY_MS = 500L
        const val SPEED = 2f
    }
}
