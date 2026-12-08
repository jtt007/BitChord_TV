package com.music.bitchord.ui.tv.audio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import com.music.bitchord.data.settings.TvAc3TranscodeMode
import com.music.bitchord.data.settings.TvAc3UpmixMode
import com.music.bitchord.data.settings.TvSettings
import java.nio.ByteBuffer

private const val TAG = "Ac3TranscodeSink"

/**
 * TV-only [AudioSink] wrapper ported from DreamPlayer's AC-3 transcoding sink.
 *
 * Wraps [DefaultAudioSink] ([delegate]): decoded E-AC-3 / Dolby Atmos 5.1 PCM
 * (and all PCM when [TvAc3TranscodeMode.ALL] is selected) is resampled/packed
 * into AC-3 via [Ac3Encoder] (`libac3enc.so`) and written to an [AudioTrack]
 * opened with [AudioFormat.ENCODING_AC3] or [AudioFormat.ENCODING_IEC61937].
 */
@OptIn(UnstableApi::class)
class Ac3TranscodeSink(
    delegate: AudioSink,
    private val modeProvider: () -> TvAc3TranscodeMode = { TvSettings.tvAc3TranscodeMode.value },
    private val upmixProvider: () -> TvAc3UpmixMode = { TvSettings.tvAc3UpmixMode.value },
) : ForwardingAudioSink(delegate) {

    private var transcoding = false
    private var audioTrack: AudioTrack? = null
    private var encoderHandle: Long = 0L
    private var useIec61937 = true
    private var inputSampleRate = 48_000
    private var pcmSampleRate = 48_000
    private var inputBytesPerSample = 2
    private var startMediaTimeUs = C.TIME_UNSET
    private var writtenFrames = 0L
    private var pcmChannels = 2
    private var inputChannels = 2
    private var volume = 1f
    private var playbackParameters = PlaybackParameters.DEFAULT
    private var skipSilence = false
    private var started = false
    private var handledEndOfStream = false
    private val pendingWrites = ArrayDeque<ByteArray>()
    private var pendingOffset = 0
    private var failStreak = 0
    private var lastSinkConfig: AudioSink.AudioSinkConfig? = null
    private var lastPreferredDevice: AudioDeviceInfo? = null
    private var bufferCalls = 0

    companion object {
        /** ~2 s of stuck audio at the renderer callback rate -> fall back to PCM. */
        private const val AUDIO_DEADLOCK_FAILURES = 60
    }

    private fun shouldTranscode(
        format: Format,
        mode: TvAc3TranscodeMode,
        upmixMode: TvAc3UpmixMode,
    ): Boolean =
        TvAc3CodecPolicy.shouldTranscodePcm(
            sampleMimeType = format.sampleMimeType,
            channelCount = format.channelCount,
            sampleRate = format.sampleRate,
            pcmEncoding = format.pcmEncoding,
            mode = mode,
            upmixMode = upmixMode,
        )

    private fun isGeneralSupportedPcm(format: Format): Boolean =
        format.sampleRate > 0 &&
            format.channelCount > 0 &&
            format.sampleMimeType == MimeTypes.AUDIO_RAW &&
            Ac3Encoder.pcmBytesPerSample(format.pcmEncoding) > 0

    override fun supportsFormat(format: Format): Boolean {
        val mode = modeProvider()
        if (mode == TvAc3TranscodeMode.OFF) {
            return super.supportsFormat(format)
        }
        val mime = format.sampleMimeType
        if (TvAc3CodecPolicy.isCompressedSurroundMime(mime)) {
            return if (TvAc3CodecPolicy.passthroughAllowedWithTranscode(mime, mode)) {
                super.supportsFormat(format)
            } else {
                false
            }
        }
        if (shouldTranscode(format, mode, upmixProvider())) return true
        if (isGeneralSupportedPcm(format)) return super.supportsFormat(format)
        if (mime?.startsWith("audio/") == true) return false
        return super.supportsFormat(format)
    }

    override fun getFormatSupport(format: Format): Int {
        val mode = modeProvider()
        if (mode == TvAc3TranscodeMode.OFF) {
            return super.getFormatSupport(format)
        }
        val mime = format.sampleMimeType
        if (TvAc3CodecPolicy.isCompressedSurroundMime(mime)) {
            return if (TvAc3CodecPolicy.passthroughAllowedWithTranscode(mime, mode)) {
                super.getFormatSupport(format)
            } else {
                AudioSink.SINK_FORMAT_UNSUPPORTED
            }
        }
        if (shouldTranscode(format, mode, upmixProvider())) {
            // Prefer PCM16 directly so FfmpegAudioRenderer and PrecisionAudioSink avoid
            // unnecessary float conversions, while still accepting 24/32-bit and float.
            return if (format.pcmEncoding == C.ENCODING_PCM_16BIT) {
                AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
            } else {
                AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING
            }
        }
        if (isGeneralSupportedPcm(format)) {
            return super.getFormatSupport(format)
        }
        if (mime?.startsWith("audio/") == true) {
            return AudioSink.SINK_FORMAT_UNSUPPORTED
        }
        return super.getFormatSupport(format)
    }

    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport {
        val mode = modeProvider()
        if (mode != TvAc3TranscodeMode.OFF &&
            !TvAc3CodecPolicy.passthroughAllowedWithTranscode(format.sampleMimeType, mode)
        ) {
            return AudioOffloadSupport.DEFAULT_UNSUPPORTED
        }
        return super.getFormatOffloadSupport(format)
    }

    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        if (transcoding) reset()
        startMediaTimeUs = C.TIME_UNSET
        writtenFrames = 0L
        handledEndOfStream = false
        failStreak = 0
        pendingWrites.clear()
        pendingOffset = 0
        bufferCalls = 0
        lastSinkConfig = audioSinkConfig

        val inputFormat = audioSinkConfig.format
        val mode = modeProvider()
        val upmixMode = upmixProvider()
        val bps = Ac3Encoder.pcmBytesPerSample(inputFormat.pcmEncoding)
        if (!shouldTranscode(inputFormat, mode, upmixMode) || bps <= 0) {
            transcoding = false
            super.configure(audioSinkConfig)
            return
        }
        if (!Ac3Encoder.ensureLoaded()) {
            Log.w(TAG, "libac3enc unavailable - falling back to delegate PCM sink")
            transcoding = false
            super.configure(audioSinkConfig)
            return
        }

        inputSampleRate = inputFormat.sampleRate
        inputChannels = inputFormat.channelCount.coerceAtLeast(1)
        inputBytesPerSample = bps
        pcmChannels = TvAc3CodecPolicy.outputChannelCount(inputChannels, upmixMode)

        val channelMask = AudioFormat.CHANNEL_OUT_STEREO
        val encodingCandidates = listOf(
            AudioFormat.ENCODING_AC3 to false,
            AudioFormat.ENCODING_IEC61937 to true,
        )
        val rateCandidates = Ac3Encoder.candidateAc3SampleRates(inputSampleRate)

        var track: AudioTrack? = null
        var selectedEnc = AudioFormat.ENCODING_AC3
        var selectedIec = false
        var selectedRate = 48_000
        var selectedBufSize = 32 * 1024

        outer@ for ((enc, isIec) in encodingCandidates) {
            for (rate in rateCandidates) {
                val minBuf = AudioTrack.getMinBufferSize(rate, channelMask, enc)
                if (minBuf <= 0) continue
                val bufSize = maxOf(minBuf * 4, 32 * 1024)
                val audioFormat = AudioFormat.Builder()
                    .setEncoding(enc)
                    .setSampleRate(rate)
                    .setChannelMask(channelMask)
                    .build()
                try {
                    track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build(),
                        )
                        .setAudioFormat(audioFormat)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setBufferSizeInBytes(bufSize)
                        .build()
                    selectedEnc = enc
                    selectedIec = isIec
                    selectedRate = rate
                    selectedBufSize = bufSize
                    break@outer
                } catch (e: Exception) {
                    Log.w(TAG, "AC3 AudioTrack failed for enc=$enc rate=$rate (${e.message})")
                }
            }
        }
        if (track == null) {
            Log.w(TAG, "AC3 AudioTrack unavailable - falling back to delegate PCM sink")
            transcoding = false
            super.configure(audioSinkConfig)
            return
        }

        val handle = Ac3Encoder.nativeOpenWithUpmix(
            inSampleRate = inputSampleRate,
            inChannels = inputChannels,
            inEncoding = inputFormat.pcmEncoding,
            outSampleRate = selectedRate,
            outChannels = pcmChannels,
            bitRate = Ac3Encoder.bitRateFor(pcmChannels),
            upmixMode = upmixMode.nativeId,
        )
        if (handle == 0L) {
            Log.w(TAG, "AC3 encoder open failed - falling back to delegate PCM sink")
            track.release()
            transcoding = false
            super.configure(audioSinkConfig)
            return
        }

        lastPreferredDevice?.let { track.preferredDevice = it }
        track.setVolume(volume)
        transcoding = true
        encoderHandle = handle
        pcmSampleRate = selectedRate
        useIec61937 = selectedIec
        audioTrack = track
        Log.i(
            TAG,
            "transcoding PCM ${inputSampleRate}Hz/${inputChannels}ch/enc=${inputFormat.pcmEncoding} -> " +
                "AC3 ${pcmSampleRate}Hz/${pcmChannels}ch upmix=$upmixMode ${if (selectedIec) "IEC61937" else "RAW"} " +
                "(enc=$selectedEnc, buf=$selectedBufSize)",
        )
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        if (!transcoding) {
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
        val track = audioTrack ?: return true
        bufferCalls++
        if (bufferCalls <= 5 || bufferCalls % 500 == 0) {
            Log.i(
                TAG,
                "handleBuffer#$bufferCalls rem=${buffer.remaining()} pos=$presentationTimeUs " +
                    "playState=${track.playState} started=$started pending=${pendingWrites.size}",
            )
        }
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
            track.play()
            started = true
        }
        if (pendingWrites.isNotEmpty() && !drainPending(track)) {
            checkAudioDeadlock(presentationTimeUs)
            return false
        }
        val remaining = buffer.remaining()
        val bytesPerFrame = inputBytesPerSample * inputChannels
        if (remaining <= 0 || bytesPerFrame <= 0) return true
        val usableBytes = (remaining / bytesPerFrame) * bytesPerFrame
        if (usableBytes <= 0) return true

        if (startMediaTimeUs == C.TIME_UNSET) startMediaTimeUs = presentationTimeUs
        val bytes = ByteArray(usableBytes)
        buffer.get(bytes)
        val samplesPerChannel = usableBytes / bytesPerFrame
        writtenFrames += samplesPerChannel
        val frames = Ac3Encoder.nativeEncode(encoderHandle, bytes, samplesPerChannel)
            ?: return true
        enqueueAc3Frames(track, frames)
        failStreak = 0
        return true
    }

    private fun checkAudioDeadlock(presentationTimeUs: Long) {
        val pendingBytes = pendingWrites.sumOf { it.size.toLong() }
        failStreak++
        if (failStreak == 1 || failStreak == 20 || failStreak == AUDIO_DEADLOCK_FAILURES) {
            Log.w(
                TAG,
                "AudioTrack not draining: pending=${pendingBytes}B failStreak=$failStreak " +
                    "playState=${audioTrack?.playState} pos=$presentationTimeUs",
            )
        }
        if (failStreak >= AUDIO_DEADLOCK_FAILURES) {
            Log.e(TAG, "AC3 track appears dead - falling back to the PCM delegate sink")
            fallbackToPcm()
        }
    }

    private fun fallbackToPcm() {
        val track = audioTrack
        pendingWrites.clear()
        pendingOffset = 0
        audioTrack = null
        started = false
        transcoding = false
        failStreak = 0
        try {
            if (encoderHandle != 0L) {
                Ac3Encoder.nativeClose(encoderHandle)
                encoderHandle = 0L
            }
            track?.let {
                if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.pause()
                it.flush()
                it.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "error releasing dead AC3 track: ${e.message}")
        }
        lastSinkConfig?.let { config ->
            try {
                super.configure(config)
            } catch (e: Exception) {
                Log.e(TAG, "PCM delegate configure failed too: ${e.message}")
            }
        }
    }

    private fun enqueueAc3Frames(track: AudioTrack, data: ByteArray) {
        if (!useIec61937) {
            pendingWrites.addLast(data)
            drainPending(track)
            return
        }
        var start = -1
        var i = 0
        while (i + 1 < data.size) {
            if (data[i] == 0x0B.toByte() && data[i + 1] == 0x77.toByte()) {
                if (start >= 0) queueAc3Frame(data, start, i)
                start = i
            }
            i++
        }
        if (start >= 0) queueAc3Frame(data, start, data.size)
        drainPending(track)
    }

    private fun queueAc3Frame(data: ByteArray, from: Int, to: Int) {
        val frame = data.copyOfRange(from, to)
        val out = if (useIec61937) {
            val packed = packAc3Iec61937(frame)
            if (packed.size < 6144) packed.copyOf(6144) else packed
        } else {
            frame
        }
        pendingWrites.addLast(out)
    }

    private fun drainPending(track: AudioTrack): Boolean {
        while (pendingWrites.isNotEmpty()) {
            val chunk = pendingWrites.first()
            val remaining = chunk.size - pendingOffset
            val written = track.write(chunk, pendingOffset, remaining, AudioTrack.WRITE_NON_BLOCKING)
            if (written < 0) {
                Log.w(TAG, "AudioTrack.write failed: $written")
                pendingWrites.clear()
                pendingOffset = 0
                return true
            }
            if (written == 0) return false
            pendingOffset += written
            if (pendingOffset >= chunk.size) {
                pendingWrites.removeFirst()
                pendingOffset = 0
            }
        }
        return true
    }

    override fun play() {
        if (transcoding) {
            audioTrack?.play()
            started = true
        } else {
            super.play()
        }
    }

    override fun pause() {
        if (transcoding) {
            started = false
            audioTrack?.pause()
        } else {
            super.pause()
        }
    }

    override fun flush() {
        if (transcoding) {
            pendingWrites.clear()
            pendingOffset = 0
            handledEndOfStream = false
            failStreak = 0
            audioTrack?.let { track ->
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                track.flush()
            }
            if (encoderHandle != 0L) Ac3Encoder.nativeFlush(encoderHandle)
            startMediaTimeUs = C.TIME_UNSET
            writtenFrames = 0L
        } else {
            super.flush()
        }
    }

    override fun reset() {
        if (transcoding) {
            pendingWrites.clear()
            pendingOffset = 0
            handledEndOfStream = false
            failStreak = 0
            audioTrack?.let { track ->
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                track.flush()
                track.release()
            }
            audioTrack = null
            if (encoderHandle != 0L) {
                Ac3Encoder.nativeClose(encoderHandle)
                encoderHandle = 0L
            }
            started = false
            transcoding = false
        } else {
            super.reset()
        }
    }

    override fun release() {
        if (transcoding) {
            reset()
        }
        super.release()
    }

    override fun handleDiscontinuity() {
        if (!transcoding) {
            super.handleDiscontinuity()
            return
        }
        if (encoderHandle != 0L) {
            val tail = Ac3Encoder.nativeDrain(encoderHandle)
            val track = audioTrack
            if (tail != null && track != null) enqueueAc3Frames(track, tail)
        }
        failStreak = 0
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (!transcoding) return super.getCurrentPositionUs(sourceEnded)
        if (inputSampleRate <= 0 || writtenFrames == 0L) return AudioSink.CURRENT_POSITION_NOT_SET
        val posUs = writtenFrames * 1_000_000L / inputSampleRate
        return if (startMediaTimeUs != C.TIME_UNSET) startMediaTimeUs + posUs else posUs
    }

    override fun isEnded(): Boolean {
        if (!transcoding) return super.isEnded()
        return handledEndOfStream && pendingWrites.isEmpty()
    }

    override fun hasPendingData(): Boolean {
        if (!transcoding) return super.hasPendingData()
        if (handledEndOfStream) return pendingWrites.isNotEmpty()
        return writtenFrames > 0
    }

    override fun playToEndOfStream() {
        if (!transcoding) {
            super.playToEndOfStream()
            return
        }
        handledEndOfStream = true
        val track = audioTrack
        if (encoderHandle != 0L && track != null) {
            val tail = Ac3Encoder.nativeDrain(encoderHandle)
            if (tail != null) enqueueAc3Frames(track, tail)
        }
        track?.play()
        started = true
    }

    override fun setPreferredDevice(audioDeviceInfo: AudioDeviceInfo?) {
        lastPreferredDevice = audioDeviceInfo
        audioTrack?.preferredDevice = audioDeviceInfo
        super.setPreferredDevice(audioDeviceInfo)
    }

    override fun setVolume(volume: Float) {
        this.volume = volume
        if (transcoding) audioTrack?.setVolume(volume) else super.setVolume(volume)
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        this.playbackParameters = playbackParameters
        if (!transcoding) super.setPlaybackParameters(playbackParameters)
    }

    override fun getPlaybackParameters(): PlaybackParameters =
        if (transcoding) playbackParameters else super.getPlaybackParameters()

    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
        skipSilence = skipSilenceEnabled
        if (!transcoding) super.setSkipSilenceEnabled(skipSilenceEnabled)
    }

    override fun getSkipSilenceEnabled(): Boolean =
        if (transcoding) skipSilence else super.getSkipSilenceEnabled()

    override fun getAudioTrackBufferSizeUs(): Long {
        if (!transcoding) return super.getAudioTrackBufferSizeUs()
        val track = audioTrack ?: return C.TIME_UNSET
        val size = track.bufferSizeInFrames
        return if (pcmSampleRate > 0) size * 1_000_000L / pcmSampleRate else C.TIME_UNSET
    }

    override fun enableTunnelingV21() {
        if (!transcoding) super.enableTunnelingV21()
    }

    override fun disableTunneling() {
        if (!transcoding) super.disableTunneling()
    }
}
