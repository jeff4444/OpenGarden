package dev.opengarden.core

import dev.opengarden.core.Handoff.Decision
import dev.opengarden.core.Handoff.Host
import dev.opengarden.core.Handoff.Situation
import dev.opengarden.core.Handoff.Why
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HandoffTest {
    /** The earbuds are worn and with the other device, which is doing [host]. */
    private fun elsewhere(host: Host) = Situation(here = false, worn = true, host = host)

    @Test
    fun nothingToDoWhenTheyAreAlreadyHereOrNotWorn() {
        assertEquals(Decision.Leave(Why.ALREADY_HERE), Handoff.decide(Situation(here = true, worn = true, host = Host.IDLE, soundHere = true, soundFor = 9_000)))
        assertEquals(Decision.Leave(Why.NOT_WORN), Handoff.decide(Situation(here = false, worn = false, host = Host.IDLE, soundHere = true, soundFor = 9_000)))
    }

    @Test
    fun pressingPlayTakesThemFromAnIdleDeviceAlmostAtOnce() {
        val pressed = elsewhere(Host.IDLE).copy(soundHere = true, startedByPerson = true, soundIsMedia = true)
        assertEquals(Decision.Wait(150, Why.PLAY_STARTED), Handoff.decide(pressed.copy(soundFor = 0)))
        assertEquals(Decision.Take(Why.PLAY_STARTED), Handoff.decide(pressed.copy(soundFor = 150)))
    }

    @Test
    fun aChimeWhileThePersonTypesDoesNotMoveThem() {
        // Seen on a Mac, 17 Nov: a notification chimed (0.2 s) while Jeff typed, the phone that had
        // the AirPods had just gone idle, and the Mac took them, because the typing made the chime
        // look "started by the person". Only media gets the quick take; a chime must last longer
        // than chimes do.
        val chime = elsewhere(Host.IDLE).copy(soundHere = true, startedByPerson = true, soundIsMedia = false)
        assertEquals(Decision.Wait(1_300, Why.SOUND_LASTED), Handoff.decide(chime.copy(soundFor = 200)))
        assertTrue(Handoff.decide(chime.copy(soundFor = 1_000)) is Decision.Wait)
        // Something that keeps going (a video in an app the Mac doesn't know) still takes them.
        assertEquals(Decision.Take(Why.SOUND_LASTED), Handoff.decide(chime.copy(soundFor = 1_500)))
    }

    @Test
    fun aNotificationNeverMovesThem() {
        // A one-second sound nobody started, with the other device idle: never long enough.
        val ding = elsewhere(Host.IDLE).copy(soundHere = true, startedByPerson = false)
        assertTrue(Handoff.decide(ding.copy(soundFor = 1_000)) is Decision.Wait)
        // The same sound while the other device is playing: not even considered.
        val overMusic = elsewhere(Host.PLAYING).copy(soundHere = true, startedByPerson = false, soundFor = 1_000)
        assertEquals(Decision.Leave(Why.NOT_STARTED_BY_PERSON), Handoff.decide(overMusic))
    }

    @Test
    fun soundThatKeepsGoingTakesThemFromAnIdleDeviceEvenUnattended() {
        val playing = elsewhere(Host.IDLE).copy(soundHere = true, startedByPerson = false, soundFor = 1_500)
        assertEquals(Decision.Take(Why.SOUND_LASTED), Handoff.decide(playing))
    }

    @Test
    fun theNewestPlayWinsOnlyWhenThePersonStartedItAndItLasts() {
        val pressed = elsewhere(Host.PLAYING).copy(soundHere = true, startedByPerson = true)
        assertEquals(Decision.Wait(1_000, Why.NEWEST_PLAY), Handoff.decide(pressed.copy(soundFor = 500)))
        assertEquals(Decision.Take(Why.NEWEST_PLAY, interrupting = true), Handoff.decide(pressed.copy(soundFor = 1_500)))
        // ...unless that is switched off, or this device was just overruled.
        assertEquals(Decision.Leave(Why.HOST_PLAYING), Handoff.decide(pressed.copy(soundFor = 5_000), Handoff.Settings(takeFromBusy = false)))
        assertEquals(Decision.Leave(Why.OVERRULED), Handoff.decide(pressed.copy(soundFor = 5_000, overruled = true)))
    }

    @Test
    fun aSoundStartedOnlyByMovingThePointerNeverInterruptsAPlayingDevice() {
        // A preview that plays where the pointer rests: touched, but nothing pressed just before.
        val hovered = elsewhere(Host.PLAYING).copy(soundHere = true, startedByPerson = true, pressedToStart = false, soundFor = 10_000)
        assertEquals(Decision.Leave(Why.NOT_STARTED_BY_PERSON), Handoff.decide(hovered))
        // The same sound with the other device idle still moves them, once it has lasted.
        val idle = elsewhere(Host.IDLE).copy(soundHere = true, startedByPerson = false, pressedToStart = false, soundIsMedia = true)
        assertTrue(Handoff.decide(idle.copy(soundFor = 1_000)) is Decision.Wait)
        assertEquals(Decision.Take(Why.SOUND_LASTED), Handoff.decide(idle.copy(soundFor = 1_500)))
    }

    @Test
    fun aCallIsNeverInterrupted() {
        val pressed = elsewhere(Host.ON_CALL).copy(soundHere = true, startedByPerson = true, soundFor = 60_000)
        assertEquals(Decision.Leave(Why.HOST_ON_CALL), Handoff.decide(pressed))
    }

    @Test
    fun withNothingPlayingTheyFollowTheDeviceInUse() {
        val usingThis = elsewhere(Host.IDLE).copy(inUse = true, hostAway = true)
        val on = Handoff.Settings(follow = true)
        assertEquals(Decision.Take(Why.IN_USE_HERE), Handoff.decide(usingThis, on))
        // Not while the other device is being used too, or is playing, or this one isn't in use.
        assertEquals(Decision.Leave(Why.NOTHING_PLAYING), Handoff.decide(usingThis.copy(hostAway = false), on))
        assertEquals(Decision.Leave(Why.NOTHING_PLAYING), Handoff.decide(usingThis.copy(host = Host.PLAYING), on))
        assertEquals(Decision.Leave(Why.NOTHING_PLAYING), Handoff.decide(usingThis.copy(inUse = false), on))
        // Not twice in quick succession, and not when switched off, which it is unless turned on.
        assertEquals(Decision.Leave(Why.NOTHING_PLAYING), Handoff.decide(usingThis.copy(sinceFollowed = 5_000), on))
        assertEquals(Decision.Leave(Why.NOTHING_PLAYING), Handoff.decide(usingThis, Handoff.Settings(follow = false)))
        assertEquals(Decision.Leave(Why.NOTHING_PLAYING), Handoff.decide(usingThis))
    }

    @Test
    fun switchingOffLeavesOnlyTheManualControls() {
        val pressed = elsewhere(Host.IDLE).copy(soundHere = true, startedByPerson = true, soundFor = 9_000)
        assertEquals(Decision.Leave(Why.SWITCHED_OFF), Handoff.decide(pressed, Handoff.Settings(switchOnPlay = false)))
    }

    @Test
    fun aDeviceOffersTheEarbudsOnlyOnceUnusedAndSilentForAWhile() {
        assertEquals(Beacon.State.BUSY, Handoff.beacon(busy = true, sinceTouched = 900_000, sinceSound = 0))
        assertEquals(Beacon.State.IDLE, Handoff.beacon(busy = false, sinceTouched = 2_000, sinceSound = 900_000))
        // Untouched, but it only just stopped playing: a stem press may resume it.
        assertEquals(Beacon.State.IDLE, Handoff.beacon(busy = false, sinceTouched = 900_000, sinceSound = 30_000))
        assertEquals(Beacon.State.AWAY, Handoff.beacon(busy = false, sinceTouched = 900_000, sinceSound = 61_000))
    }

    @Test
    fun airPodsStateIsReadAsFlags() {
        assertEquals(Host.NONE, Handoff.hostFromAirPods(0x00))
        for (idle in listOf(0x04, 0x08, 0x0C)) assertEquals(Host.IDLE, Handoff.hostFromAirPods(idle))
        for (playing in listOf(0x05, 0x09, 0x0D)) assertEquals(Host.PLAYING, Handoff.hostFromAirPods(playing))
        for (call in listOf(0x06, 0x07)) assertEquals(Host.ON_CALL, Handoff.hostFromAirPods(call))
    }

    @Test
    fun beingTakenStraightBackMidSongMeansBackingOff() {
        val overrule = Handoff.Overrule()
        overrule.tookFromBusy(now = 1_000)
        assertTrue(overrule.lost(now = 4_000, stillPlaying = true))
        assertTrue(overrule.active(now = 10_000))
        assertFalse(overrule.active(now = 4_000 + Handoff.Overrule.FOR))
    }

    @Test
    fun losingThemLaterOrAfterStoppingIsNotBeingOverruled() {
        val later = Handoff.Overrule()
        later.tookFromBusy(now = 1_000)
        assertFalse(later.lost(now = 1_000 + Handoff.Overrule.WITHIN, stillPlaying = true))
        val stopped = Handoff.Overrule()
        stopped.tookFromBusy(now = 1_000)
        assertFalse(stopped.lost(now = 5_000, stillPlaying = false))
        assertFalse(stopped.active(now = 6_000))
        // And a loss with no take from a busy device before it means nothing.
        assertFalse(Handoff.Overrule().lost(now = 5_000, stillPlaying = true))
    }
}
