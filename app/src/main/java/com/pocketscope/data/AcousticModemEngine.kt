package com.pocketscope.data

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import com.pocketscope.dsp.DecodedPacket
import com.pocketscope.dsp.FskDemodulator
import com.pocketscope.dsp.FskModulator
import com.pocketscope.dsp.ModemConfig
import com.pocketscope.dsp.ModemSpeed
import com.pocketscope.dsp.ModemTelemetry
import com.pocketscope.dsp.RxState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

/**
 * Android 48 kHz full-duplex audio transceiver for the 1.8 kHz / 2.6 kHz BFSK acoustic modem.
 *
 * - TX uses [AudioTrack] on a background thread to play CPFSK frames (supports loopback while RX runs).
 * - RX uses [AudioRecord] on a background thread feeding [FskDemodulator] and throttling telemetry
 *   callbacks to ~20 FPS so the Compose UI stays silky smooth.
 */
class AcousticModemEngine {

    private val listening = AtomicBoolean(false)
    private val transmitting = AtomicBoolean(false)
    private val currentSpeed = AtomicReference(ModemSpeed.FAST_40BPS)

    @Volatile
    private var rxThread: Thread? = null

    @Volatile
    private var txThread: Thread? = null

    @Volatile
    private var activeDemodulator: FskDemodulator? = null

    fun isListening(): Boolean = listening.get()

    fun isTransmitting(): Boolean = transmitting.get()

    /**
     * Dynamically updates the receiver baud rate while listening (or for the next session).
     */
    fun updateSpeed(speed: ModemSpeed) {
        currentSpeed.set(speed)
        activeDemodulator?.reconfigure(ModemConfig(speed = speed))
    }

    /**
     * Starts continuous 48 kHz microphone capture and BFSK demodulation on a background thread.
     */
    @SuppressLint("MissingPermission")
    fun startListening(
        speed: ModemSpeed,
        onTelemetry: (ModemTelemetry) -> Unit,
        onPacketDecoded: (DecodedPacket) -> Unit,
        onError: ((String) -> Unit)? = null
    ) {
        if (listening.getAndSet(true)) return
        currentSpeed.set(speed)

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            var record: AudioRecord? = null
            try {
                val config = ModemConfig(speed = currentSpeed.get())
                val demod = FskDemodulator(initialConfig = config)
                activeDemodulator = demod

                val minBufBytes = AudioRecord.getMinBufferSize(
                    config.sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufferBytes = max(minBufBytes * 2, READ_CHUNK_SAMPLES * 2 * 4)

                record = createBestAudioRecord(config.sampleRateHz, bufferBytes)
                if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                    listening.set(false)
                    onTelemetry(ModemTelemetry(rxState = RxState.IDLE))
                    onError?.invoke("无法初始化麦克风录音（48 kHz）")
                    return@Thread
                }

                record.startRecording()
                val readBuf = ShortArray(READ_CHUNK_SAMPLES)
                var lastTelemetryMs = 0L

                onTelemetry(ModemTelemetry(rxState = RxState.LISTENING))

                while (listening.get()) {
                    val read = record.read(readBuf, 0, readBuf.size)
                    if (read > 0) {
                        val packets = demod.process(readBuf, read)
                        for (pkt in packets) {
                            onPacketDecoded(pkt)
                        }

                        val now = System.currentTimeMillis()
                        if (now - lastTelemetryMs >= TELEMETRY_INTERVAL_MS || packets.isNotEmpty()) {
                            lastTelemetryMs = now
                            onTelemetry(demod.telemetry())
                        }
                    } else if (read < 0) {
                        break
                    }
                }
            } catch (se: SecurityException) {
                onError?.invoke("缺少麦克风录音权限 (RECORD_AUDIO)")
            } catch (e: Exception) {
                onError?.invoke("接收引擎异常: ${e.message ?: "未知错误"}")
            } finally {
                try {
                    record?.stop()
                } catch (_: Exception) {
                }
                try {
                    record?.release()
                } catch (_: Exception) {
                }
                activeDemodulator = null
                listening.set(false)
                onTelemetry(ModemTelemetry(rxState = RxState.IDLE))
            }
        }, "AcousticModem-RX")

        rxThread = thread
        thread.start()
    }

    fun stopListening() {
        listening.set(false)
        val t = rxThread
        rxThread = null
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(400)
            } catch (_: InterruptedException) {
            }
        }
    }

    /**
     * Encodes [text] as a CPFSK acoustic frame and plays it via [AudioTrack] at 48 kHz.
     * Safe to invoke while [startListening] is active for single-phone loopback testing.
     */
    fun transmit(
        text: String,
        speed: ModemSpeed,
        onStateChange: (Boolean) -> Unit,
        onPreviewReady: ((FloatArray) -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            onError?.invoke("发送内容不能为空")
            return
        }
        if (!transmitting.compareAndSet(false, true)) {
            return
        }

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            var track: AudioTrack? = null
            onStateChange(true)
            try {
                val config = ModemConfig(speed = speed)
                val modulated = FskModulator.modulateText(trimmed, config)

                // Emit a short normalized waveform preview (e.g. 240 points around bit transition)
                onPreviewReady?.invoke(buildWaveformPreview(modulated, PREVIEW_POINTS))

                // 60 ms lead-in silence lets the speaker amp wake cleanly without clipping bit 0
                val leadSilence = ShortArray((config.sampleRateHz * 0.06).toInt())
                val pcm = ShortArray(leadSilence.size + modulated.size)
                System.arraycopy(modulated, 0, pcm, leadSilence.size, modulated.size)

                val minBufBytes = AudioTrack.getMinBufferSize(
                    config.sampleRateHz,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufferBytes = max(minBufBytes * 2, WRITE_CHUNK_SAMPLES * 2 * 2)

                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(config.sampleRateHz)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                track.play()

                var offset = 0
                while (transmitting.get() && offset < pcm.size) {
                    val toWrite = min(WRITE_CHUNK_SAMPLES, pcm.size - offset)
                    val written = track.write(pcm, offset, toWrite)
                    if (written <= 0) break
                    offset += written
                }

                // Wait briefly for the hardware playback buffer to drain before stopping
                if (transmitting.get()) {
                    try {
                        Thread.sleep(120)
                    } catch (_: InterruptedException) {
                    }
                }
            } catch (e: Exception) {
                onError?.invoke("声波发送失败: ${e.message ?: "未知错误"}")
            } finally {
                try {
                    track?.pause()
                    track?.flush()
                    track?.stop()
                } catch (_: Exception) {
                }
                try {
                    track?.release()
                } catch (_: Exception) {
                }
                transmitting.set(false)
                onStateChange(false)
            }
        }, "AcousticModem-TX")

        txThread = thread
        thread.start()
    }

    fun stopTransmit() {
        transmitting.set(false)
        val t = txThread
        txThread = null
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(300)
            } catch (_: InterruptedException) {
            }
        }
    }

    fun release() {
        stopTransmit()
        stopListening()
    }

    @SuppressLint("MissingPermission")
    private fun createBestAudioRecord(sampleRateHz: Int, bufferBytes: Int): AudioRecord? {
        val candidates = intArrayOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in candidates) {
            try {
                val rec = AudioRecord(
                    source,
                    sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                rec.release()
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun buildWaveformPreview(pcm: ShortArray, targetPoints: Int): FloatArray {
        if (pcm.isEmpty()) return FloatArray(0)
        // Take a slice spanning a bit boundary (~400 samples) so both 1.8kHz and 2.6kHz are visible
        val start = min(pcm.size / 6, max(0, pcm.size - targetPoints))
        val count = min(targetPoints, pcm.size - start)
        return FloatArray(count) { i -> pcm[start + i] / 32768f }
    }

    companion object {
        private const val READ_CHUNK_SAMPLES = 512
        private const val WRITE_CHUNK_SAMPLES = 1024
        private const val TELEMETRY_INTERVAL_MS = 50L // ~20 FPS
        private const val PREVIEW_POINTS = 240
    }
}
