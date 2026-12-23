package com.localasr.subtitle.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

class AudioCaptureManager(
    private val scope: CoroutineScope,
    private val onPcmFrame: (ByteArray, Int) -> Unit,
    private val onAudioStatus: (hasSignal: Boolean, sourceLabel: String) -> Unit
) {
    private var audioRecord: AudioRecord? = null
    private var captureJob: Job? = null

    @SuppressLint("MissingPermission")
    fun start(mediaProjection: MediaProjection?, useMicFallback: Boolean) {
        stop()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_BYTES * 4)

        val (record, label) = if (!useMicFallback && mediaProjection != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val captureCfg = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val rec = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(captureCfg)
                .build()
            rec to "系统内录 (免Root)"
        } else {
            val rec = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .build()
            rec to "麦克风收音 (兜底)"
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("AudioRecord 初始化失败 ($label)")
        }

        audioRecord = record
        record.startRecording()
        onAudioStatus(false, label)

        captureJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(FRAME_BYTES)
            var silentFrames = 0
            var lastReportedSignal = false

            while (isActive) {
                val n = record.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                if (n > 0) {
                    onPcmFrame(buf, n)
                    val peak = computePeak16(buf, n)
                    val active = peak > 120
                    if (active) {
                        silentFrames = 0
                        if (!lastReportedSignal) {
                            lastReportedSignal = true
                            onAudioStatus(true, label)
                        }
                    } else {
                        silentFrames++
                        if (silentFrames == 75 && lastReportedSignal) { // ~3s 无声
                            lastReportedSignal = false
                            onAudioStatus(false, label)
                        }
                    }
                } else if (n < 0) {
                    Log.w(TAG, "AudioRecord read error: $n")
                    break
                }
            }
        }
    }

    private fun computePeak16(bytes: ByteArray, length: Int): Int {
        var maxPeak = 0
        var i = 0
        while (i + 1 < length) {
            val lo = bytes[i].toInt() and 0xFF
            val hi = bytes[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val a = abs(sample)
            if (a > maxPeak) maxPeak = a
            i += 2
        }
        return maxPeak
    }

    fun stop() {
        captureJob?.cancel()
        captureJob = null
        audioRecord?.let { rec ->
            try {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            } catch (_: Exception) {
            }
            try {
                rec.release()
            } catch (_: Exception) {
            }
        }
        audioRecord = null
    }

    companion object {
        private const val TAG = "AudioCaptureManager"
        const val SAMPLE_RATE = 16000
        // 40ms @ 16kHz 16-bit mono = 640 samples * 2 bytes = 1280 bytes
        const val FRAME_BYTES = 1280
    }
}
