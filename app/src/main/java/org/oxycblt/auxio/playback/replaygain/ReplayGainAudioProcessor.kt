/*
 * Copyright (c) 2022 Auxio Project
 * ReplayGainAudioProcessor.kt is part of Auxio.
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
 
package org.oxycblt.auxio.playback.replaygain

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import javax.inject.Inject
import kotlin.math.pow
import org.oxycblt.auxio.playback.PlaybackSettings
import org.oxycblt.auxio.playback.service.AuxioTag
import org.oxycblt.musikr.Album
import org.oxycblt.musikr.tag.ReplayGainAdjustment
import timber.log.Timber as L

/**
 * An [AudioProcessor] that handles ReplayGain values and their amplification of the audio stream.
 * Instead of leveraging the volume attribute like other implementations, this system manipulates
 * the bitstream itself to modify the volume, which allows the use of positive ReplayGain values.
 *
 * Note: This audioprocessor requires [org.oxycblt.auxio.playback.service.ExoPlaybackStateHolder]'s
 * automatic [AuxioTag] application to function properly.
 *
 * @author Alexander Capehart (OxygenCobalt)
 */
@OptIn(markerClass = [UnstableApi::class])
class ReplayGainAudioProcessor
@Inject
constructor(
    private val playbackSettings: PlaybackSettings,
) : BaseAudioProcessor(), PlaybackSettings.Listener {
    private var currentConfig: GainConfig? = null
    @Volatile private var currentVolume: Float = 1f
    private val gainLock = Any()
    private val period = Timeline.Period()
    private val window = Timeline.Window()

    fun attach() {
        playbackSettings.registerListener(this)
    }

    /** Remove this instance from the components required for it to function correctly. */
    fun release() {
        playbackSettings.unregisterListener(this)
    }

    // --- OVERRIDES ---

    override fun onReplayGainSettingsChanged() {
        synchronized(gainLock) {
            recomputeVolume()
        }
    }

    // --- REPLAYGAIN PARSING ---

    /**
     * Updates the volume adjustment based on the given [Format].
     *
     * @param song The [Format] of the currently playing track, or null if nothing is playing.
     */
    private fun recomputeVolume() {
        val config = currentConfig
        if (config?.gain == null) {
            L.d("No gain, disabling adjustment")
            currentVolume = 1f
            return
        }

        L.d("Applying ReplayGain adjustment ${config.gain}")

        val preAmp = playbackSettings.replayGainPreAmp

        // ReplayGain is configurable, so determine what to do based off of the mode.
        val resolvedAdjustment: Float? =
            when (playbackSettings.replayGainMode) {
                // User wants no adjustment.
                ReplayGainMode.OFF -> {
                    L.d("ReplayGain is off")
                    null
                }
                // User wants track gain to be preferred. Default to album gain only if
                // there is no track gain.
                ReplayGainMode.TRACK -> {
                    L.d("Using track strategy")
                    config.gain.track ?: config.gain.album
                }
                // User wants album gain to be preferred. Default to track gain only if
                // here is no album gain.
                ReplayGainMode.ALBUM -> {
                    L.d("Using album strategy")
                    config.gain.album ?: config.gain.track
                }
                // User wants album gain to be used when in an album, track gain otherwise.
                ReplayGainMode.DYNAMIC -> {
                    L.d("Using dynamic strategy")
                    config.gain.album?.takeIf {
                        config.dynamicQualified
                    } ?: config.gain.track
                }
            }

        val amplifiedAdjustment =
            if (resolvedAdjustment != null) {
                // Successfully resolved an adjustment, apply the corresponding pre-amp
                L.d("Applying with pre-amp")
                resolvedAdjustment + preAmp.with
            } else {
                // No adjustment found, use the corresponding user-defined pre-amp
                L.d("Applying without pre-amp")
                preAmp.without
            }

        L.d("Applying ReplayGain adjustment ${amplifiedAdjustment}db")

        // Final adjustment along the volume curve.
        currentVolume = 10f.pow(amplifiedAdjustment / 20f)
    }

    // --- AUDIO PROCESSOR IMPLEMENTATION ---

    // Set by onConfigure, used by queueInput -- was hardcoded to exactly 2 (16-bit), which meant
    // this processor -- sitting in the AudioProcessor chain ahead of *every* output path,
    // DAC or speaker -- rejected anything else outright
    // (AudioProcessor.UnhandledAudioFormatException),
    // forcing the renderer to decode down to 16-bit even for a genuinely 24-bit source so this
    // processor could accept it at all. Confirmed, reproduced: a real 24-bit/96kHz FLAC
    // (ffprobe: bits_per_raw_sample=24) was still seen by UsbAudioOutputProvider as a 16-bit
    // track, meaning no 24-bit content ever actually got bit-perfect treatment through this
    // app, independent of USB vs speaker. Now handles 16/24/32-bit PCM (2/3/4 bytes), all signed
    // little-endian, which covers every encoding UsbAudioOutputProvider's own encodingFor() maps
    // a device format to.
    private var bytesPerSample = 2
    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        synchronized(gainLock) {
            val periodUid = streamMetadata.periodUid
            if (streamMetadata.timeline.isEmpty || periodUid == null) {
                currentConfig = null
                recomputeVolume()
                return // e.g. AudioProcessingPipeline.reset() passes StreamMetadata.DEFAULT
            }
            streamMetadata.timeline.getPeriodByUid(periodUid, period)
            streamMetadata.timeline.getWindow(period.windowIndex, window)
            val tag = window.mediaItem.localConfiguration?.tag as? AuxioTag
            if (tag == null) {
                currentConfig = null
                recomputeVolume()
                return
            }
            currentConfig =
                GainConfig(
                    gain = tag.song.replayGainAdjustment,
                    dynamicQualified = tag.parent is Album && tag.parent == tag.song.album,
                )
            recomputeVolume()
        }
    }

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat,
    ): AudioProcessor.AudioFormat {
        val bytes =
            when (inputAudioFormat.encoding) {
                C.ENCODING_PCM_16BIT -> 2
                C.ENCODING_PCM_24BIT -> 3
                C.ENCODING_PCM_32BIT -> 4
                else -> null
            }
        if (bytes == null) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        bytesPerSample = bytes
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val volume = currentVolume
        val pos = inputBuffer.position()
        val limit = inputBuffer.limit()
        val buffer = replaceOutputBuffer(limit - pos)
        val bytes = bytesPerSample

        if (volume == 1f) {
            // Nothing to adjust, just copy the audio data.
            // isActive is technically a much better way of doing a no-op like this, but since
            // the adjustment can change during playback I'm largely forced to do this.
            buffer.put(inputBuffer.slice())
        } else {
            // Full-scale range for whatever bit depth this is, e.g. +-32768 for 16-bit,
            // +-8388608 for 24-bit -- same clamping purpose as before (prevents a sample
            // amplified past full scale from wrapping around on truncation and popping), just
            // generalized instead of hardcoded to Short's range.
            val maxValue = (1L shl (bytes * 8 - 1)) - 1
            val minValue = -(1L shl (bytes * 8 - 1))
            for (i in pos until limit step bytes) {
                var sample = inputBuffer.getLeSigned(i, bytes)
                sample = (sample * volume).toLong().coerceIn(minValue, maxValue)
                buffer.putLeSigned(sample, bytes)
            }
        }

        inputBuffer.position(limit)
        buffer.flip()
    }

    /** Reads a little-endian signed integer of [bytes] length from the [ByteBuffer] at [at]. */
    private fun ByteBuffer.getLeSigned(at: Int, bytes: Int): Long {
        var value = 0L
        for (b in 0 until bytes) {
            value = value or ((get(at + b).toLong() and 0xFF) shl (8 * b))
        }
        // Sign-extend from `bytes * 8` bits up to a full Long.
        val shift = 64 - bytes * 8
        return (value shl shift) shr shift
    }

    override fun onReset() {
        super.onReset()
        synchronized(gainLock) {
            currentConfig = null
            recomputeVolume()
        }
    }

    /** Writes a little-endian signed integer of [bytes] length to the end of the [ByteBuffer]. */
    private fun ByteBuffer.putLeSigned(value: Long, bytes: Int) {
        for (b in 0 until bytes) {
            put(((value shr (8 * b)) and 0xFF).toByte())
        }
    }

    private data class GainConfig(
        val gain: ReplayGainAdjustment?,
        val dynamicQualified: Boolean,
    )
}
