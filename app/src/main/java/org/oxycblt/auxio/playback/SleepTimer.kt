/*
 * Copyright (c) 2026 Auxio Project
 * SleepTimer.kt is part of Auxio.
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

import android.os.SystemClock
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.oxycblt.auxio.playback.state.PlaybackStateManager
import org.oxycblt.auxio.playback.state.Progression
import timber.log.Timber as L

/**
 * Pauses playback after a chosen duration, or when the current track finishes. Pausing (rather than
 * stopping) means playback resumes normally the next time the user presses play.
 */
interface SleepTimer {
    /** What the timer is currently doing. */
    val state: StateFlow<State>

    /**
     * Pause playback after [durationMs] of actual playback time, replacing any running timer. The
     * countdown holds while playback is paused and resumes when it does.
     */
    fun startIn(durationMs: Long)

    /** Pause playback when the currently playing track ends, replacing any running timer. */
    fun startAtEndOfTrack()

    /** Cancel the running timer, if any. */
    fun cancel()

    sealed interface State {
        data object Inactive : State

        /**
         * Counting down. [remainingMs] was left as of [runningSinceMs] (on
         * [SystemClock.elapsedRealtime]'s clock), or is simply what's left if [runningSinceMs] is
         * null because playback is paused.
         */
        data class Countdown(val remainingMs: Long, val runningSinceMs: Long?) : State {
            /** The time left at [nowMs], on the same clock as [runningSinceMs]. */
            fun remainingAt(nowMs: Long) =
                if (runningSinceMs != null) {
                    (remainingMs - (nowMs - runningSinceMs)).coerceAtLeast(0)
                } else {
                    remainingMs
                }
        }

        data object EndOfTrack : State
    }
}

@Singleton
@Suppress("TooManyFunctions") // Small, cohesive listener + timer state machine.
class SleepTimerImpl
internal constructor(
    private val playbackManager: PlaybackStateManager,
    private val scope: CoroutineScope,
    private val now: () -> Long,
) : SleepTimer, PlaybackStateManager.Listener {
    @Inject
    constructor(
        playbackManager: PlaybackStateManager
    ) : this(
        playbackManager,
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        SystemClock::elapsedRealtime,
    )

    private val _state = MutableStateFlow<SleepTimer.State>(SleepTimer.State.Inactive)
    override val state: StateFlow<SleepTimer.State>
        get() = _state

    private var job: Job? = null

    override fun startIn(durationMs: Long) {
        require(durationMs > 0) { "Sleep timer duration must be positive" }
        arm(SleepTimer.State.Countdown(durationMs, now()))
        scheduleCountdown(durationMs)
        // Start held if nothing is playing right now.
        syncCountdown(playbackManager.progression.isPlaying)
    }

    override fun startAtEndOfTrack() {
        arm(SleepTimer.State.EndOfTrack)
        scheduleEndOfTrack()
    }

    override fun cancel() {
        job?.cancel()
        job = null
        if (_state.value != SleepTimer.State.Inactive) {
            L.d("Sleep timer cancelled")
            _state.value = SleepTimer.State.Inactive
            playbackManager.removeListener(this)
        }
    }

    private fun arm(newState: SleepTimer.State) {
        job?.cancel()
        if (_state.value == SleepTimer.State.Inactive) {
            playbackManager.addListener(this)
        }
        L.d("Sleep timer armed: $newState")
        _state.value = newState
    }

    private fun fire() {
        L.d("Sleep timer fired, pausing")
        playbackManager.playing(false)
        cancel()
    }

    private fun scheduleCountdown(remainingMs: Long) {
        job?.cancel()
        job =
            scope.launch {
                delay(remainingMs)
                fire()
            }
    }

    /** Hold the countdown while paused, and pick it back up when playback resumes. */
    private fun syncCountdown(isPlaying: Boolean) {
        val countdown = _state.value as? SleepTimer.State.Countdown ?: return
        val running = countdown.runningSinceMs != null
        if (isPlaying == running) return
        val remaining = countdown.remainingAt(now())
        if (isPlaying) {
            _state.value = SleepTimer.State.Countdown(remaining, now())
            scheduleCountdown(remaining)
        } else {
            job?.cancel()
            job = null
            _state.value = SleepTimer.State.Countdown(remaining, null)
        }
    }

    /**
     * (Re)schedule the end-of-track pause from the latest known position. Called again on every
     * progression/track change, since seeking, pausing and track changes all move the target.
     */
    private fun scheduleEndOfTrack() {
        job?.cancel()
        job = null
        val progression = playbackManager.progression
        val song = playbackManager.currentSong ?: return
        if (!progression.isPlaying) return
        val remainingMs =
            (song.durationMs - progression.calculateElapsedPositionMs()).coerceAtLeast(0)
        job = scope.launch {
            delay(remainingMs)
            fire()
        }
    }

    // Only registered while the timer is armed.

    override fun onProgressionChanged(progression: Progression) {
        syncCountdown(progression.isPlaying)
        if (_state.value == SleepTimer.State.EndOfTrack) scheduleEndOfTrack()
    }

    override fun onIndexMoved(index: Int) {
        if (_state.value == SleepTimer.State.EndOfTrack) scheduleEndOfTrack()
    }

    override fun onSessionEnded() = cancel()
}

/** The durations, in minutes, offered when starting a sleep timer. */
@Suppress("MagicNumber") val SLEEP_TIMER_PRESET_MINUTES = intArrayOf(5, 10, 15, 30, 45, 60)

/** Milliseconds in a minute, for converting sleep timer presets. */
const val SLEEP_TIMER_MS_PER_MINUTE = 60_000L
