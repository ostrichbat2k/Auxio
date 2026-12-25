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
import io.mockk.verifyOrder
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

    private fun TestScope.timer(fadeMs: Long = 0) =
        SleepTimerImpl(manager, this.backgroundScope, { currentTime }, fadeMs)

    @Test
    fun countdownPausesOnceAndGoesInactive() = runTest {
        val timer = timer()
        timer.startIn(1_000)
        assertEquals(SleepTimer.State.Countdown(1_000), timer.state.value)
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
    fun fadeLowersVolumeThenPausesThenRestores() = runTest {
        val timer = timer(fadeMs = 1_000)
        timer.startIn(10_000)
        advanceTimeBy(8_999)
        runCurrent()
        verify(exactly = 0) { manager.volume(any()) }
        advanceTimeBy(600)
        runCurrent()
        verify(atLeast = 1) { manager.volume(match { it < 1f }) }
        verify(exactly = 0) { manager.playing(false) }
        advanceTimeBy(1_000)
        runCurrent()
        verifyOrder {
            manager.volume(0f)
            manager.playing(false)
            manager.volume(1f)
        }
        assertEquals(SleepTimer.State.Inactive, timer.state.value)
    }

    @Test
    fun cancelDuringFadeRestoresVolume() = runTest {
        val timer = timer(fadeMs = 1_000)
        timer.startIn(10_000)
        advanceTimeBy(9_500)
        runCurrent()
        timer.cancel()
        verify { manager.volume(1f) }
        advanceTimeBy(5_000)
        runCurrent()
        verify(exactly = 0) { manager.playing(false) }
    }
}
