package com.pocketscope.protocol

/**
 * Decoded binary protocol frame exchanged between STM32 (HX32F4) and PocketScope Android app.
 *
 * Frame layout:
 * `[0xAA] [0x55] [Cmd:1B] [Len:1B (0..32)] [Payload:Len B] [Checksum:1B]`
 * where `Checksum = Cmd XOR Len XOR Payload[0] XOR ... XOR Payload[Len - 1]`.
 */
data class PocketFrame(
    val cmd: Byte,
    val payload: ByteArray
) {
    /**
     * Decodes [payload] as a little-endian signed 16-bit integer array (`int16[]`).
     */
    fun decodeInt16Channels(): ShortArray {
        require(payload.size % 2 == 0) {
            "Channel payload length must be even, was ${payload.size}"
        }
        val count = payload.size / 2
        return ShortArray(count) { i ->
            val lo = payload[i * 2].toInt() and 0xFF
            val hi = payload[i * 2 + 1].toInt() and 0xFF
            ((hi shl 8) or lo).toShort()
        }
    }

    /**
     * Decodes a 4-byte control/parameter payload into `(paramId, targetValue)`
     * where `paramId` is an unsigned 16-bit little-endian integer (`0..65535`)
     * and `targetValue` is a signed 16-bit little-endian integer.
     */
    fun decodeParamCommand(): Pair<Int, Short> {
        require(payload.size == 4) {
            "Param command payload must be 4 bytes, was ${payload.size}"
        }
        val idLo = payload[0].toInt() and 0xFF
        val idHi = payload[1].toInt() and 0xFF
        val paramId = (idHi shl 8) or idLo

        val valLo = payload[2].toInt() and 0xFF
        val valHi = payload[3].toInt() and 0xFF
        val targetValue = ((valHi shl 8) or valLo).toShort()

        return paramId to targetValue
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PocketFrame) return false
        return cmd == other.cmd && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = cmd.toInt()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

/**
 * Encoder and checksum helper for the PocketScope binary frame protocol.
 */
object FrameCodec {
    const val HEADER_0: Byte = 0xAA.toByte()
    const val HEADER_1: Byte = 0x55.toByte()

    const val CMD_WAVEFORM_DATA: Byte = 0x01
    const val CMD_CONTROL_PARAM: Byte = 0x10

    // Shared STM32 HX32F4 control parameter IDs (matches pocket_scope_proto.h)
    const val PARAM_LED_MASK: Int = 0x0001       // bit0..7 -> PE8..PE15; -1 = auto heartbeat
    const val PARAM_BUZZER_FREQ: Int = 0x0002    // 0 = OFF, 200..4000 Hz on PB4 (TIM3_CH1)
    const val PARAM_SIGNAL_MODE: Int = 0x0003    // 0 = Mic ADC(PA1), 1 = Dual-Tone, 2 = Square
    const val PARAM_SAMPLE_DIV: Int = 0x0004     // 1 = 100Hz, 2 = 50Hz, 5 = 20Hz
    const val PARAM_STREAM_EN: Int = 0x0005      // 1 = ON, 0 = PAUSED

    const val MAX_PAYLOAD_LEN: Int = 32
    const val FRAME_OVERHEAD_BYTES: Int = 5 // 2B header + 1B cmd + 1B len + 1B checksum

    fun computeChecksum(cmd: Byte, payload: ByteArray, length: Int = payload.size): Byte {
        require(length in 0..MAX_PAYLOAD_LEN && length <= payload.size) {
            "Invalid payload length: $length (payload.size=${payload.size})"
        }
        var xor = (cmd.toInt() and 0xFF) xor (length and 0xFF)
        for (i in 0 until length) {
            xor = xor xor (payload[i].toInt() and 0xFF)
        }
        return xor.toByte()
    }

    fun encode(cmd: Byte, payload: ByteArray = ByteArray(0)): ByteArray {
        require(payload.size <= MAX_PAYLOAD_LEN) {
            "Payload length ${payload.size} exceeds MAX_PAYLOAD_LEN ($MAX_PAYLOAD_LEN)"
        }
        val frame = ByteArray(FRAME_OVERHEAD_BYTES + payload.size)
        frame[0] = HEADER_0
        frame[1] = HEADER_1
        frame[2] = cmd
        frame[3] = payload.size.toByte()
        payload.copyInto(frame, destinationOffset = 4)
        frame[4 + payload.size] = computeChecksum(cmd, payload)
        return frame
    }

    fun encodeWaveformChannels(channels: ShortArray): ByteArray {
        val payloadLen = channels.size * 2
        require(payloadLen <= MAX_PAYLOAD_LEN) {
            "Too many channels (${channels.size}); max is ${MAX_PAYLOAD_LEN / 2}"
        }
        val payload = ByteArray(payloadLen)
        for (i in channels.indices) {
            val value = channels[i].toInt()
            payload[i * 2] = (value and 0xFF).toByte()
            payload[i * 2 + 1] = ((value ushr 8) and 0xFF).toByte()
        }
        return encode(CMD_WAVEFORM_DATA, payload)
    }

    fun encodeParamCommand(paramId: Int, targetValue: Short): ByteArray {
        require(paramId in 0..0xFFFF) {
            "paramId must be in 0..65535, was $paramId"
        }
        val value = targetValue.toInt()
        val payload = byteArrayOf(
            (paramId and 0xFF).toByte(),
            ((paramId ushr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte(),
            ((value ushr 8) and 0xFF).toByte()
        )
        return encode(CMD_CONTROL_PARAM, payload)
    }
}

/**
 * Streaming byte-oriented state-machine parser for [PocketFrame].
 *
 * Resilient against:
 * - Sticky frames (multiple frames in one read buffer)
 * - Split / fragmented frames (arriving byte-by-byte or across arbitrary chunks)
 * - Prefix noise, repeated `0xAA` bytes, invalid lengths, and corrupted checksums
 *   (including rescanning buffered bytes after a false `0xAA 0x55` header).
 */
class FrameParser {

    private enum class State {
        WAIT_HEADER_0,
        WAIT_HEADER_1,
        READ_CMD,
        READ_LEN,
        READ_PAYLOAD,
        READ_CHECKSUM
    }

    private var state: State = State.WAIT_HEADER_0
    private var currentCmd: Byte = 0
    private var expectedLen: Int = 0
    private var payloadIndex: Int = 0
    private val payloadBuf = ByteArray(FrameCodec.MAX_PAYLOAD_LEN)

    // Stores raw bytes received after a matched 0xAA 0x55 header so we can resync
    // without losing a valid frame that started inside a false header's body.
    private val rawAfterHeader = ByteArray(FrameCodec.MAX_PAYLOAD_LEN + 3)
    private var rawAfterHeaderLen = 0

    var framesDecoded: Int = 0
        private set
    var checksumErrors: Int = 0
        private set
    var invalidLengthErrors: Int = 0
        private set

    fun reset() {
        resetFrameState()
        framesDecoded = 0
        checksumErrors = 0
        invalidLengthErrors = 0
    }

    private fun resetFrameState() {
        state = State.WAIT_HEADER_0
        currentCmd = 0
        expectedLen = 0
        payloadIndex = 0
        rawAfterHeaderLen = 0
    }

    /**
     * Feeds a single byte into the parser and returns the decoded [PocketFrame] if one completed.
     * For streams where rescanning after a corrupted frame might recover a frame, prefer [feed]
     * with a [ByteArray] or [feedByte].
     */
    fun feed(byte: Byte): PocketFrame? {
        val frames = feedByte(byte)
        return frames.firstOrNull()
    }

    /**
     * Feeds a single byte and returns all frames completed by this byte.
     */
    fun feedByte(byte: Byte): List<PocketFrame> {
        val out = mutableListOf<PocketFrame>()
        val queue = ArrayDeque<Byte>()
        queue.addLast(byte)
        processQueue(queue, out)
        return out
    }

    /**
     * Feeds [length] bytes from [bytes] (starting at [offset]) and returns all decoded frames in order.
     */
    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): List<PocketFrame> {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "Invalid slice: offset=$offset, length=$length, size=${bytes.size}"
        }
        val out = mutableListOf<PocketFrame>()
        val queue = ArrayDeque<Byte>(length)
        for (i in offset until offset + length) {
            queue.addLast(bytes[i])
        }
        processQueue(queue, out)
        return out
    }

    private fun processQueue(queue: ArrayDeque<Byte>, out: MutableList<PocketFrame>) {
        while (queue.isNotEmpty()) {
            val b = queue.removeFirst()
            when (state) {
                State.WAIT_HEADER_0 -> {
                    if (b == FrameCodec.HEADER_0) {
                        state = State.WAIT_HEADER_1
                    }
                }

                State.WAIT_HEADER_1 -> {
                    when (b) {
                        FrameCodec.HEADER_1 -> {
                            rawAfterHeaderLen = 0
                            state = State.READ_CMD
                        }
                        FrameCodec.HEADER_0 -> {
                            // Stay in WAIT_HEADER_1 for sequences like 0xAA 0xAA 0x55
                            state = State.WAIT_HEADER_1
                        }
                        else -> {
                            state = State.WAIT_HEADER_0
                        }
                    }
                }

                State.READ_CMD -> {
                    rawAfterHeader[rawAfterHeaderLen++] = b
                    currentCmd = b
                    state = State.READ_LEN
                }

                State.READ_LEN -> {
                    rawAfterHeader[rawAfterHeaderLen++] = b
                    val len = b.toInt() and 0xFF
                    if (len > FrameCodec.MAX_PAYLOAD_LEN) {
                        invalidLengthErrors++
                        rescanBufferedBytes(queue)
                    } else {
                        expectedLen = len
                        payloadIndex = 0
                        state = if (len == 0) State.READ_CHECKSUM else State.READ_PAYLOAD
                    }
                }

                State.READ_PAYLOAD -> {
                    rawAfterHeader[rawAfterHeaderLen++] = b
                    payloadBuf[payloadIndex++] = b
                    if (payloadIndex == expectedLen) {
                        state = State.READ_CHECKSUM
                    }
                }

                State.READ_CHECKSUM -> {
                    rawAfterHeader[rawAfterHeaderLen++] = b
                    val expectedChecksum = FrameCodec.computeChecksum(currentCmd, payloadBuf, expectedLen)
                    if (b == expectedChecksum) {
                        val payloadCopy = payloadBuf.copyOf(expectedLen)
                        framesDecoded++
                        out.add(PocketFrame(currentCmd, payloadCopy))
                        resetFrameState()
                    } else {
                        checksumErrors++
                        rescanBufferedBytes(queue)
                    }
                }
            }
        }
    }

    /**
     * Re-injects the bytes collected after the false `0xAA 0x55` header to the front of [queue]
     * so any genuine frame starting within those bytes is still recovered.
     */
    private fun rescanBufferedBytes(queue: ArrayDeque<Byte>) {
        val count = rawAfterHeaderLen
        for (i in count - 1 downTo 0) {
            queue.addFirst(rawAfterHeader[i])
        }
        resetFrameState()
    }
}
