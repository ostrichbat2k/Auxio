/*
 * Copyright (c) 2026 Auxio Project
 * SleepTimerTest.kt is part of Auxio.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */


package org.oxycblt.auxio.playback

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.oxycblt.auxio.playback.state.PlaybackStateManager
import org.oxycblt.auxio.playback.state.Progression
import org.oxycblt.musikr.Song

@OptIn(ExperimentalCoroutinesApi::class)
class SleepTimerTest {
    private val manager = mockk<PlaybackStateManager>(relaxed = true)

    private fun progression(playing: Boolean) =
        mockk<Progression> {
            every { isPlaying } returns playing
            every { calculateElapsedPositionMs() } returns 0L
        }

    init {
        every { manager.progression } returns progression(true)
    }

    private fun TestScope.timer() = SleepTimerImpl(manager, this.backgroundScope, { currentTime })

    @Test
    fun countdownPausesOnceAndGoesInactive() = runTest {
        val timer = timer()
        timer.startIn(1_000)
        assertEquals(SleepTimer.State.Countdown(1_000, 0), timer.state.value)
        advanceTimeBy(999)
        runCurrent()
        verify(exactly = 0) { manager.playing(false) }
        advanceTimeBy(2)
        runCurrent()
        verify(exactly = 1) { manager.playing(false) }
        assertEquals(SleepTimer.State.Inactive, timer.state.value)
        verify { manager.removeListener(timer) }
    }

    @Test
    fun cancelPreventsPause() = runTest {
        val timer = timer()
        timer.startIn(1_000)
        timer.cancel()
        advanceTimeBy(5_000)
        runCurrent()
        verify(exactly = 0) { manager.playing(false) }
        assertEquals(SleepTimer.State.Inactive, timer.state.value)
    }

    @Test
    fun restartReplacesRunningTimer() = runTest {
        val timer = timer()
        timer.startIn(1_000)
        timer.startIn(3_000)
        advanceTimeBy(1_500)
        runCurrent()
        verify(exactly = 0) { manager.playing(false) }
        advanceTimeBy(2_000)
        runCurrent()
        verify(exactly = 1) { manager.playing(false) }
    }

    @Test
    fun endOfTrackPausesWhenRemainingTimeElapses() = runTest {
        val song = mockk<Song> { every { durationMs } returns 10_000L }
        val progression =
            mockk<Progression> {
                every { isPlaying } returns true
                every { calculateElapsedPositionMs() } returns 4_000L
            }
        every { manager.currentSong } returns song
        every { manager.progression } returns progression
        val timer = timer()
        timer.startAtEndOfTrack()
        assertEquals(SleepTimer.State.EndOfTrack, timer.state.value)
        advanceTimeBy(5_999)
        runCurrent()
        verify(exactly = 0) { manager.playing(false) }
        advanceTimeBy(2)
        runCurrent()
        verify(exactly = 1) { manager.playing(false) }
    }

    @Test
    fun sessionEndCancels() = runTest {
        val timer = timer()
        timer.startIn(1_000)
        timer.onSessionEnded()
        assertEquals(SleepTimer.State.Inactive, timer.state.value)
    }

    @Test
    fun pausingHoldsTheCountdown() = runTest {
        val timer = timer()
        timer.startIn(10_000)
        advanceTimeBy(4_000)
        runCurrent()
        timer.onProgressionChanged(progression(false))
        assertEquals(SleepTimer.State.Countdown(6_000, null), timer.state.value)
        advanceTimeBy(60_000)
        runCurrent()
        verify(exactly = 0) { manager.playing(false) }
    }

    @Test
    fun resumingContinuesFromWhereItHeld() = runTest {
        val timer = timer()
        timer.startIn(10_000)
        advanceTimeBy(4_000)
        runCurrent()
        timer.onProgressionChanged(progression(false))
        advanceTimeBy(60_000)
        timer.onProgressionChanged(progression(true))
        advanceTimeBy(5_999)
        runCurrent()
        verify(exactly = 0) { manager.playing(false) }
        advanceTimeBy(2)
        runCurrent()
        verify(exactly = 1) { manager.playing(false) }
    }

    @Test
    fun startingWhilePausedStartsHeld() = runTest {
        every { manager.progression } returns progression(false)
        val timer = timer()
        timer.startIn(10_000)
        assertEquals(SleepTimer.State.Countdown(10_000, null), timer.state.value)
        advanceTimeBy(60_000)
        runCurrent()
        verify(exactly = 0) { manager.playing(false) }
    }

    @Test
    fun remainingAtCountsOnlyRunningTime() {
        val running = SleepTimer.State.Countdown(10_000, 1_000)
        assertEquals(7_000, running.remainingAt(4_000))
        assertEquals(0, running.remainingAt(99_000))
        assertEquals(5_000, SleepTimer.State.Countdown(5_000, null).remainingAt(99_000))
    }
}
