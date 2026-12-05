package com.pocketscope.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Baud-rate presets for the acoustic BFSK modem.
 */
enum class ModemSpeed(
    val bps: Int,
    val label: String,
    val bitDurationMs: Int
) {
    FAST_40BPS(bps = 40, label = "40 bps 标准", bitDurationMs = 25),
    ROBUST_20BPS(bps = 20, label = "20 bps 强抗噪", bitDurationMs = 50)
}

/**
 * Physical & link layer configuration for the 1.8 kHz / 2.6 kHz BFSK acoustic modem.
 */
data class ModemConfig(
    val sampleRateHz: Int = 48_000,
    val f0Hz: Double = 1800.0,
    val f1Hz: Double = 2600.0,
    val fNoiseHz: Double = 2200.0,
    val speed: ModemSpeed = ModemSpeed.FAST_40BPS,
    val amplitude: Double = 0.75
) {
    val samplesPerBit: Int
        get() = sampleRateHz / speed.bps

    val oversampleFactor: Int
        get() = 8

    val hopSamples: Int
        get() = samplesPerBit / oversampleFactor

    /** Middle 50% of a symbol duration — provides 25% guard interval on each side against reverb. */
    val windowSamples: Int
        get() = samplesPerBit / 2

    companion object {
        const val PREAMBLE_BYTE: Int = 0xAA
        const val SFD_BYTE: Int = 0xD3
        const val MAX_PAYLOAD_BYTES: Int = 64
    }
}

/**
 * Receiver finite-state machine status for UI telemetry.
 */
enum class RxState(val label: String) {
    IDLE("待机"),
    LISTENING("监听中"),
    SYNC_LOCKED("同步锁定"),
    RECEIVING("收包中"),
    CRC_OK("CRC 通过"),
    CRC_FAIL("CRC 校验失败")
}

/**
 * Real-time telemetry snapshot emitted by [FskDemodulator] for UI visualization.
 */
data class ModemTelemetry(
    val e0Norm: Float = 0f,
    val e1Norm: Float = 0f,
    val snrDb: Float = 0f,
    val rxState: RxState = RxState.IDLE,
    val liveBits: String = "",
    val syncScore: Float = 0f
)

/**
 * A decoded link-layer frame from [FskDemodulator].
 */
data class DecodedPacket(
    val text: String,
    val payload: ByteArray,
    val crcOk: Boolean,
    val snrDb: Float,
    val timestampMs: Long
)

/**
 * Standard CRC-8 (polynomial 0x07, init 0x00, no reflection).
 */
object Crc8 {
    private const val POLY = 0x07

    fun compute(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Byte {
        var crc = 0
        for (i in offset until (offset + length)) {
            crc = crc xor (data[i].toInt() and 0xFF)
            for (bit in 0 until 8) {
                crc = if ((crc and 0x80) != 0) {
                    ((crc shl 1) xor POLY) and 0xFF
                } else {
                    (crc shl 1) and 0xFF
                }
            }
        }
        return crc.toByte()
    }

    fun verify(data: ByteArray, expectedCrc: Byte): Boolean = compute(data) == expectedCrc
}

/**
 * Continuous-Phase BFSK (CPFSK) framer and modulator.
 *
 * Frame layout:
 * `[0xAA, 0xAA]` (16-bit preamble) + `[0xD3]` (8-bit SFD) + `[Len]` (1..64) + `[Payload]` + `[CRC-8]`
 * where CRC-8 covers `[Len] + [Payload]`.
 */
object FskModulator {

    fun encodeFrame(payload: ByteArray): ByteArray {
        require(payload.isNotEmpty() && payload.size <= ModemConfig.MAX_PAYLOAD_BYTES) {
            "Payload length must be in 1..${ModemConfig.MAX_PAYLOAD_BYTES}, got ${payload.size}"
        }
        val crcInput = ByteArray(1 + payload.size)
        crcInput[0] = payload.size.toByte()
        System.arraycopy(payload, 0, crcInput, 1, payload.size)
        val crc = Crc8.compute(crcInput)

        val frame = ByteArray(3 + 1 + payload.size + 1)
        frame[0] = ModemConfig.PREAMBLE_BYTE.toByte()
        frame[1] = ModemConfig.PREAMBLE_BYTE.toByte()
        frame[2] = ModemConfig.SFD_BYTE.toByte()
        frame[3] = payload.size.toByte()
        System.arraycopy(payload, 0, frame, 4, payload.size)
        frame[frame.lastIndex] = crc
        return frame
    }

    fun encodeText(text: String): ByteArray {
        val raw = text.toByteArray(Charsets.UTF_8)
        val clipped = if (raw.size > ModemConfig.MAX_PAYLOAD_BYTES) {
            raw.copyOf(ModemConfig.MAX_PAYLOAD_BYTES)
        } else {
            raw
        }
        return encodeFrame(clipped)
    }

    /**
     * Modulates a UTF-8 text payload into 16-bit PCM CPFSK samples.
     */
    fun modulateText(text: String, config: ModemConfig = ModemConfig()): ShortArray {
        val raw = text.toByteArray(Charsets.UTF_8)
        require(raw.isNotEmpty()) { "Text payload must not be empty" }
        val clipped = if (raw.size > ModemConfig.MAX_PAYLOAD_BYTES) {
            raw.copyOf(ModemConfig.MAX_PAYLOAD_BYTES)
        } else {
            raw
        }
        return modulate(clipped, config)
    }

    /**
     * Modulates raw payload bytes (wrapped into a full frame) into 16-bit PCM CPFSK samples.
     */
    fun modulate(payload: ByteArray, config: ModemConfig = ModemConfig()): ShortArray {
        val frame = encodeFrame(payload)
        return modulateFrame(frame, config)
    }

    /**
     * Modulates an already-encoded frame byte array into 16-bit PCM CPFSK samples.
     * Applies a 2 ms raised-cosine fade-in/fade-out and appends a short silent tail so the
     * receiver's sliding window flushes the last bit cleanly.
     */
    fun modulateFrame(frame: ByteArray, config: ModemConfig = ModemConfig()): ShortArray {
        val samplesPerBit = config.samplesPerBit
        val totalBits = frame.size * 8
        val signalSamples = totalBits * samplesPerBit
        val tailSilenceSamples = samplesPerBit / 2
        val output = ShortArray(signalSamples + tailSilenceSamples)

        val fs = config.sampleRateHz.toDouble()
        val omega0 = 2.0 * PI * config.f0Hz / fs
        val omega1 = 2.0 * PI * config.f1Hz / fs
        val fadeSamples = min((config.sampleRateHz * 0.002).toInt(), samplesPerBit / 4)
        val maxAmp = (Short.MAX_VALUE * config.amplitude.coerceIn(0.05, 0.98))

        var phase = 0.0
        var outIdx = 0

        for (byteVal in frame) {
            val b = byteVal.toInt() and 0xFF
            for (bitPos in 7 downTo 0) {
                val bit = (b ushr bitPos) and 1
                val omega = if (bit == 1) omega1 else omega0
                for (s in 0 until samplesPerBit) {
                    var env = 1.0
                    if (outIdx < fadeSamples) {
                        env = 0.5 * (1.0 - cos(PI * outIdx / fadeSamples))
                    } else if (outIdx >= signalSamples - fadeSamples) {
                        val remain = signalSamples - 1 - outIdx
                        env = 0.5 * (1.0 - cos(PI * remain / fadeSamples))
                    }
                    val sample = sin(phase) * maxAmp * env
                    output[outIdx] = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    phase += omega
                    if (phase >= 2.0 * PI) {
                        phase -= 2.0 * PI
                    }
                    outIdx++
                }
            }
        }
        return output
    }
}

/**
 * Real-time 8x-oversampled Goertzel BFSK demodulator with 24-bit preamble+SFD correlation sync
 * and middle-50% guard-interval bit slicing.
 */
class FskDemodulator(
    initialConfig: ModemConfig = ModemConfig(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onPacketDecoded: ((DecodedPacket) -> Unit)? = null
) {
    var config: ModemConfig = initialConfig
        private set

    private var windowSamples = initialConfig.windowSamples
    private var hopSamples = initialConfig.hopSamples
    private var oversample = initialConfig.oversampleFactor

    // Precomputed Goertzel coefficients & Hann window for current config
    private var hannWindow = DoubleArray(0)
    private var coeff0 = 0.0
    private var coeff1 = 0.0
    private var coeffN = 0.0

    // Sliding PCM ring buffer of length windowSamples
    private var sampleRing = DoubleArray(0)
    private var ringWritePos = 0
    private var samplesFilled = 0
    private var samplesSinceHop = 0

    // 24-bit sync header template: 0xAA, 0xAA, 0xD3 (MSB first -> +1 for 1, -1 for 0)
    private val syncBitsCount = 24
    private val syncTemplate = DoubleArray(syncBitsCount) { idx ->
        val byteIdx = idx / 8
        val bitPos = 7 - (idx % 8)
        val byteVal = when (byteIdx) {
            0, 1 -> ModemConfig.PREAMBLE_BYTE
            else -> ModemConfig.SFD_BYTE
        }
        if (((byteVal ushr bitPos) and 1) == 1) 1.0 else -1.0
    }

    // Oversampled soft-bit and SNR history for correlation sync
    private var historyLen = 0
    private var softHistory = DoubleArray(0)
    private var snrHistory = DoubleArray(0)
    private var historyWritePos = 0
    private var historyCount = 0

    // Internal demodulator state
    private enum class InternalState {
        SEARCHING,
        PEAK_TRACKING,
        RECEIVING_LEN,
        RECEIVING_BODY
    }

    private var state = InternalState.SEARCHING
    private var bestSyncScore = 0.0
    private var trackingHops = 0
    private var plateauStartHop = 0
    private var plateauEndHop = 0
    private var hopsUntilNextBit = 0

    // Bit/byte assembly
    private var currentByte = 0
    private var bitIndexInByte = 0
    private var expectedPayloadLen = 0
    private var bodyBuffer = ByteArray(ModemConfig.MAX_PAYLOAD_BYTES + 1) // payload + crc
    private var bodyBytesRead = 0
    private var frameSnrSum = 0.0
    private var frameSnrCount = 0

    // Telemetry state
    private var latestE0Norm = 0f
    private var latestE1Norm = 0f
    private var latestSnrDb = 0f
    private var latestSyncScore = 0f
    private var latestRxState = RxState.LISTENING
    private var resultHoldHops = 0
    private val liveBitsBuffer = StringBuilder(48)

    private val decodedPackets = ArrayList<DecodedPacket>()

    init {
        reconfigure(initialConfig)
    }

    fun reconfigure(newConfig: ModemConfig) {
        config = newConfig
        windowSamples = newConfig.windowSamples
        hopSamples = newConfig.hopSamples
        oversample = newConfig.oversampleFactor

        hannWindow = DoubleArray(windowSamples) { i ->
            0.5 * (1.0 - cos(2.0 * PI * i / (windowSamples - 1)))
        }
        coeff0 = 2.0 * cos(2.0 * PI * newConfig.f0Hz / newConfig.sampleRateHz)
        coeff1 = 2.0 * cos(2.0 * PI * newConfig.f1Hz / newConfig.sampleRateHz)
        coeffN = 2.0 * cos(2.0 * PI * newConfig.fNoiseHz / newConfig.sampleRateHz)

        sampleRing = DoubleArray(windowSamples)
        historyLen = syncBitsCount * oversample + oversample
        softHistory = DoubleArray(historyLen)
        snrHistory = DoubleArray(historyLen)
        reset()
    }

    fun reset() {
        sampleRing.fill(0.0)
        ringWritePos = 0
        samplesFilled = 0
        samplesSinceHop = 0

        softHistory.fill(0.0)
        snrHistory.fill(0.0)
        historyWritePos = 0
        historyCount = 0

        state = InternalState.SEARCHING
        bestSyncScore = 0.0
        trackingHops = 0
        plateauStartHop = 0
        plateauEndHop = 0
        hopsUntilNextBit = 0
        currentByte = 0
        bitIndexInByte = 0
        expectedPayloadLen = 0
        bodyBytesRead = 0
        frameSnrSum = 0.0
        frameSnrCount = 0

        latestE0Norm = 0f
        latestE1Norm = 0f
        latestSnrDb = 0f
        latestSyncScore = 0f
        latestRxState = RxState.LISTENING
        resultHoldHops = 0
        liveBitsBuffer.setLength(0)
    }

    /**
     * Feeds a chunk of 16-bit PCM audio samples into the demodulator.
     * Returns any packets completed during this chunk.
     */
    fun process(samples: ShortArray, count: Int = samples.size): List<DecodedPacket> {
        decodedPackets.clear()
        val n = min(count, samples.size)
        for (i in 0 until n) {
            sampleRing[ringWritePos] = samples[i] / 32768.0
            ringWritePos++
            if (ringWritePos >= windowSamples) ringWritePos = 0
            if (samplesFilled < windowSamples) samplesFilled++

            samplesSinceHop++
            if (samplesSinceHop >= hopSamples) {
                samplesSinceHop = 0
                if (samplesFilled >= windowSamples) {
                    processHop()
                }
            }
        }
        return if (decodedPackets.isEmpty()) emptyList() else decodedPackets.toList()
    }

    fun telemetry(): ModemTelemetry = ModemTelemetry(
        e0Norm = latestE0Norm,
        e1Norm = latestE1Norm,
        snrDb = latestSnrDb,
        rxState = latestRxState,
        liveBits = liveBitsBuffer.toString(),
        syncScore = latestSyncScore
    )

    private fun processHop() {
        val e0 = goertzelPower(coeff0)
        val e1 = goertzelPower(coeff1)
        val en = goertzelPower(coeffN)

        val signalPower = max(e0, e1)
        val snrLinear = signalPower / (en + 1e-12)
        val snrDb = (10.0 * log10(snrLinear.coerceAtLeast(1e-4))).coerceIn(-10.0, 45.0)
        val softBit = (e1 - e0) / (e1 + e0 + 1e-12)

        latestE0Norm = powerToBarNorm(e0)
        latestE1Norm = powerToBarNorm(e1)
        latestSnrDb = snrDb.toFloat()

        // Push into oversampled history
        softHistory[historyWritePos] = softBit
        snrHistory[historyWritePos] = snrDb
        val latestIdx = historyWritePos
        historyWritePos++
        if (historyWritePos >= historyLen) historyWritePos = 0
        if (historyCount < historyLen) historyCount++

        if (resultHoldHops > 0) {
            resultHoldHops--
            if (resultHoldHops == 0 && state == InternalState.SEARCHING) {
                latestRxState = RxState.LISTENING
            }
        }

        when (state) {
            InternalState.SEARCHING -> {
                if (historyCount >= (syncBitsCount - 1) * oversample + 1) {
                    val (score, avgSnr) = computeSyncCorrelation(latestIdx)
                    latestSyncScore = score.coerceIn(0.0, 1.0).toFloat()
                    if (score >= SYNC_THRESHOLD && avgSnr >= MIN_SYNC_SNR_DB && signalPower >= MIN_SIGNAL_POWER) {
                        state = InternalState.PEAK_TRACKING
                        bestSyncScore = score
                        trackingHops = 0
                        plateauStartHop = 0
                        plateauEndHop = 0
                        latestRxState = RxState.SYNC_LOCKED
                    }
                }
            }

            InternalState.PEAK_TRACKING -> {
                trackingHops++
                val (score, _) = computeSyncCorrelation(latestIdx)
                latestSyncScore = score.coerceIn(0.0, 1.0).toFloat()

                if (score > bestSyncScore + PLATEAU_EPS) {
                    bestSyncScore = score
                    plateauStartHop = trackingHops
                    plateauEndHop = trackingHops
                } else if (score >= bestSyncScore - PLATEAU_TOLERANCE) {
                    plateauEndHop = trackingHops
                }

                val droppedFromPeak = score < bestSyncScore - PEAK_DROP_THRESHOLD
                val timedOut = trackingHops >= oversample
                if (droppedFromPeak || timedOut) {
                    // Use the midpoint of the top plateau so both clean (flat-top) and noisy (sharp)
                    // correlation peaks lock onto the exact symbol center.
                    val centerHop = (plateauStartHop + plateauEndHop) / 2
                    val hopsSinceCenter = trackingHops - centerHop
                    hopsUntilNextBit = max(1, oversample - hopsSinceCenter)
                    state = InternalState.RECEIVING_LEN
                    currentByte = 0
                    bitIndexInByte = 0
                    bodyBytesRead = 0
                    frameSnrSum = 0.0
                    frameSnrCount = 0
                    liveBitsBuffer.setLength(0)
                    latestRxState = RxState.SYNC_LOCKED
                }
            }

            InternalState.RECEIVING_LEN, InternalState.RECEIVING_BODY -> {
                hopsUntilNextBit--
                if (hopsUntilNextBit <= 0) {
                    hopsUntilNextBit = oversample
                    val bit = if (e1 >= e0) 1 else 0
                    frameSnrSum += snrDb
                    frameSnrCount++
                    appendLiveBit(bit)
                    onDataBit(bit)
                }
            }
        }
    }

    private fun onDataBit(bit: Int) {
        currentByte = (currentByte shl 1) or bit
        bitIndexInByte++
        if (bitIndexInByte < 8) return

        val byteVal = currentByte and 0xFF
        currentByte = 0
        bitIndexInByte = 0

        if (state == InternalState.RECEIVING_LEN) {
            if (byteVal !in 1..ModemConfig.MAX_PAYLOAD_BYTES) {
                // Invalid length -> false sync, abort immediately
                abortToSearch()
                return
            }
            expectedPayloadLen = byteVal
            bodyBytesRead = 0
            state = InternalState.RECEIVING_BODY
            latestRxState = RxState.RECEIVING
        } else {
            bodyBuffer[bodyBytesRead++] = byteVal.toByte()
            if (bodyBytesRead >= expectedPayloadLen + 1) {
                finishFrame()
            }
        }
    }

    private fun finishFrame() {
        val payload = bodyBuffer.copyOf(expectedPayloadLen)
        val receivedCrc = bodyBuffer[expectedPayloadLen]

        val crcInput = ByteArray(1 + expectedPayloadLen)
        crcInput[0] = expectedPayloadLen.toByte()
        System.arraycopy(payload, 0, crcInput, 1, expectedPayloadLen)
        val crcOk = Crc8.verify(crcInput, receivedCrc)

        val avgSnr = if (frameSnrCount > 0) (frameSnrSum / frameSnrCount).toFloat() else latestSnrDb
        val text = if (crcOk) String(payload, Charsets.UTF_8) else String(payload, Charsets.UTF_8)
        val packet = DecodedPacket(
            text = text,
            payload = payload,
            crcOk = crcOk,
            snrDb = avgSnr,
            timestampMs = clockMs()
        )
        decodedPackets.add(packet)
        onPacketDecoded?.invoke(packet)

        // Clear sync history so the tail of this frame cannot falsely re-trigger
        softHistory.fill(0.0)
        historyCount = 0
        state = InternalState.SEARCHING
        latestSyncScore = 0f
        latestRxState = if (crcOk) RxState.CRC_OK else RxState.CRC_FAIL
        resultHoldHops = oversample * 6
    }

    private fun abortToSearch() {
        state = InternalState.SEARCHING
        latestRxState = RxState.LISTENING
        latestSyncScore = 0f
    }

    private fun appendLiveBit(bit: Int) {
        if (liveBitsBuffer.length >= 36) {
            liveBitsBuffer.deleteCharAt(0)
        }
        liveBitsBuffer.append(if (bit == 1) '1' else '0')
    }

    private fun computeSyncCorrelation(latestIdx: Int): Pair<Double, Double> {
        var corrSum = 0.0
        var snrSum = 0.0
        for (k in 0 until syncBitsCount) {
            val lag = (syncBitsCount - 1 - k) * oversample
            var idx = latestIdx - lag
            if (idx < 0) idx += historyLen
            corrSum += syncTemplate[k] * softHistory[idx]
            snrSum += snrHistory[idx]
        }
        return (corrSum / syncBitsCount) to (snrSum / syncBitsCount)
    }

    /**
     * Goertzel single-bin DFT power over the current Hann-windowed ring buffer.
     * Normalized by window length squared so power is independent of baud rate.
     */
    private fun goertzelPower(coeff: Double): Double {
        var sPrev = 0.0
        var sPrev2 = 0.0
        var idx = ringWritePos
        val n = windowSamples
        for (i in 0 until n) {
            val x = sampleRing[idx] * hannWindow[i]
            val s = x + coeff * sPrev - sPrev2
            sPrev2 = sPrev
            sPrev = s
            idx++
            if (idx >= n) idx = 0
        }
        val power = sPrev2 * sPrev2 + sPrev * sPrev - coeff * sPrev * sPrev2
        // Normalize by (N / 4)^2 for Hann window so full-scale sine yields ~1.0
        val norm = (n * 0.25)
        return max(0.0, power) / (norm * norm)
    }

    private fun powerToBarNorm(power: Double): Float {
        if (power <= 1e-10) return 0f
        val rms = sqrt(power)
        val dbFs = 20.0 * log10(rms.coerceAtLeast(1e-6))
        // Map [-65 dBFS, -5 dBFS] -> [0.0, 1.0]
        return ((dbFs + 65.0) / 60.0).toFloat().coerceIn(0f, 1f)
    }

    companion object {
        private const val SYNC_THRESHOLD = 0.78
        private const val MIN_SYNC_SNR_DB = 5.0
        private const val MIN_SIGNAL_POWER = 1e-7
        private const val PLATEAU_EPS = 0.015
        private const val PLATEAU_TOLERANCE = 0.03
        private const val PEAK_DROP_THRESHOLD = 0.05
    }
}
