package com.pocketscope.data

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import com.pocketscope.dsp.DopplerDetector
import com.pocketscope.dsp.DopplerFrameResult
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/**
 * Full-duplex ultrasonic transceiver using Android [AudioTrack] (18.5 kHz carrier emission)
 * and [AudioRecord] (48 kHz echo capture with 75% overlap sliding-window STFT).
 */
class DopplerRadarEngine {

    @Volatile
    var isRunning: Boolean = false
        private set

    private val detector = DopplerDetector()
    private var txThread: Thread? = null
    private var rxThread: Thread? = null
    private var audioTrack: AudioTrack? = null
    private var audioRecord: AudioRecord? = null

    fun setCarrierHz(hz: Double) {
        detector.carrierHz = hz
    }

    fun setSensitivity(sensitivity: Float) {
        detector.sensitivity = sensitivity
    }

    fun recalibrateBaseline() {
        detector.recalibrateBaseline()
    }

    /**
     * Starts simultaneous ultrasonic transmission and echo reception.
     * Caller must hold `Manifest.permission.RECORD_AUDIO`.
     */
    @SuppressLint("MissingPermission")
    fun start(
        carrierHz: Double = DopplerDetector.DEFAULT_CARRIER_HZ,
        sensitivity: Float = 1.0f,
        onFrame: (DopplerFrameResult) -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        stop()

        detector.carrierHz = carrierHz
        detector.sensitivity = sensitivity
        detector.reset()

        val sampleRate = SAMPLE_RATE_HZ
        val minTxBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(max(minTxBuf * 2, 8192))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            onError("超声波发射初始化失败: ${e.message ?: "未知错误"}")
            return false
        }

        val minRxBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val record = createAudioRecord(sampleRate, max(minRxBuf * 2, FFT_SIZE * 4))
        if (record == null) {
            track.release()
            onError("麦克风采集初始化失败，请确认已授予录音权限")
            return false
        }

        audioTrack = track
        audioRecord = record
        isRunning = true

        // 1. Ultrasonic Continuous-Wave (CW) Transmitter thread
        txThread = Thread({
            val chunk = ShortArray(TX_CHUNK_SAMPLES)
            var phase = 0.0
            var totalEmitted = 0L
            val fadeSamples = (sampleRate * 0.025).toLong() // 25ms soft fade-in to prevent click
            val twoPi = 2.0 * PI
            val maxAmp = Short.MAX_VALUE * 0.72

            try {
                track.play()
                while (isRunning) {
                    val f0 = detector.carrierHz
                    val phaseStep = twoPi * f0 / sampleRate
                    for (i in chunk.indices) {
                        val env = if (totalEmitted < fadeSamples) {
                            totalEmitted.toDouble() / fadeSamples.toDouble()
                        } else {
                            1.0
                        }
                        chunk[i] = (sin(phase) * maxAmp * env).toInt().toShort()
                        phase += phaseStep
                        if (phase >= twoPi) phase -= twoPi
                        totalEmitted++
                    }
                    val written = track.write(chunk, 0, chunk.size)
                    if (written < 0) break
                }
            } catch (_: Exception) {
                // Stopped externally
            }
        }, "PocketScope-DopplerTx").apply { start() }

        // 2. Echo Receiver + Overlapping STFT Analysis thread
        rxThread = Thread({
            val hopShorts = ShortArray(HOP_SIZE)
            val windowDoubles = DoubleArray(FFT_SIZE)
            var filled = 0
            val invScale = 1.0 / 32768.0

            try {
                record.startRecording()
                while (isRunning) {
                    val read = record.read(hopShorts, 0, hopShorts.size)
                    if (read <= 0) continue

                    if (filled < FFT_SIZE) {
                        val toCopy = minOf(read, FFT_SIZE - filled)
                        for (i in 0 until toCopy) {
                            windowDoubles[filled + i] = hopShorts[i] * invScale
                        }
                        filled += toCopy
                        if (filled < FFT_SIZE) continue
                    } else {
                        // Slide window left by `read` samples and append latest chunk
                        if (read >= FFT_SIZE) {
                            val offset = read - FFT_SIZE
                            for (i in 0 until FFT_SIZE) {
                                windowDoubles[i] = hopShorts[offset + i] * invScale
                            }
                        } else {
                            windowDoubles.copyInto(windowDoubles, destinationOffset = 0, startIndex = read, endIndex = FFT_SIZE)
                            val dstStart = FFT_SIZE - read
                            for (i in 0 until read) {
                                windowDoubles[dstStart + i] = hopShorts[i] * invScale
                            }
                        }
                    }

                    val res = detector.processFrame(windowDoubles, System.currentTimeMillis())
                    onFrame(res)
                }
            } catch (e: Exception) {
                if (isRunning) {
                    onError("雷达录音异常: ${e.message ?: "未知错误"}")
                }
            }
        }, "PocketScope-DopplerRx").apply { start() }

        return true
    }

    fun stop() {
        isRunning = false

        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }

        txThread?.join(200)
        rxThread?.join(200)
        txThread = null
        rxThread = null

        try {
            audioTrack?.release()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioTrack = null
        audioRecord = null
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(sampleRate: Int, bufferBytes: Int): AudioRecord? {
        // Prefer UNPROCESSED to avoid voice AGC / high-frequency roll-off filters on 18.5 kHz
        val sources = listOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (src in sources) {
            try {
                val rec = AudioRecord(
                    src,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                rec.release()
            } catch (_: Exception) {
                // Try next audio source
            }
        }
        return null
    }

    companion object {
        const val SAMPLE_RATE_HZ = 48_000
        const val FFT_SIZE = DopplerDetector.DEFAULT_FFT_SIZE
        const val HOP_SIZE = 1024 // ~21.3 ms per STFT frame (~47 FPS)
        private const val TX_CHUNK_SAMPLES = 1024
    }
}
