package com.pocketscope.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class FrameCodecTest {

    @Test
    fun encodeWaveformChannels_matchesWireFormatSpecification() {
        // 3 channels: 0x0102 (258), -1 (0xFFFF), 0x1234 (4660)
        val channels = shortArrayOf(0x0102, -1, 0x1234)
        val encoded = FrameCodec.encodeWaveformChannels(channels)

        // Header(2) + Cmd(1) + Len(1) + Payload(6) + Checksum(1) = 11 bytes
        assertEquals(11, encoded.size)
        assertEquals(0xAA.toByte(), encoded[0])
        assertEquals(0x55.toByte(), encoded[1])
        assertEquals(FrameCodec.CMD_WAVEFORM_DATA, encoded[2])
        assertEquals(6.toByte(), encoded[3])

        // Little-endian int16 payload bytes
        assertArrayEquals(
            byteArrayOf(0x02, 0x01, 0xFF.toByte(), 0xFF.toByte(), 0x34, 0x12),
            encoded.copyOfRange(4, 10)
        )

        // XOR checksum over Cmd ^ Len ^ Payload
        val expectedXor = (0x01 xor 0x06 xor 0x02 xor 0x01 xor 0xFF xor 0xFF xor 0x34 xor 0x12).toByte()
        assertEquals(expectedXor, encoded[10])

        val parser = FrameParser()
        val frames = parser.feed(encoded)
        assertEquals(1, frames.size)
        assertEquals(FrameCodec.CMD_WAVEFORM_DATA, frames[0].cmd)
        assertArrayEquals(channels, frames[0].decodeInt16Channels())
    }

    @Test
    fun encodeAndDecodeParamCommand_preservesUnsignedIdAndSignedValue() {
        val raw = FrameCodec.encodeParamCommand(paramId = 0x1234, targetValue = -320)
        val parser = FrameParser()
        val frames = parser.feed(raw)
        assertEquals(1, frames.size)
        assertEquals(FrameCodec.CMD_CONTROL_PARAM, frames[0].cmd)

        val (paramId, targetValue) = frames[0].decodeParamCommand()
        assertEquals(0x1234, paramId)
        assertEquals((-320).toShort(), targetValue)
    }

    @Test
    fun parser_handlesEmptyPayloadAndMaxPayloadFrames() {
        val emptyFrame = FrameCodec.encode(FrameCodec.CMD_WAVEFORM_DATA, ByteArray(0))
        val maxChannels = ShortArray(16) { i -> (i * 100 - 800).toShort() }
        val maxFrame = FrameCodec.encodeWaveformChannels(maxChannels)

        val parser = FrameParser()
        val decoded = parser.feed(emptyFrame + maxFrame)
        assertEquals(2, decoded.size)
        assertEquals(0, decoded[0].payload.size)
        assertArrayEquals(maxChannels, decoded[1].decodeInt16Channels())
    }

    @Test
    fun parser_handlesStickyAndFragmentedFramesAcrossArbitraryChunks() {
        val f1 = FrameCodec.encodeWaveformChannels(shortArrayOf(10, -20, 30))
        val f2 = FrameCodec.encodeParamCommand(paramId = 2, targetValue = 500)
        val f3 = FrameCodec.encodeWaveformChannels(shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE))
        val stream = f1 + f2 + f3

        // 1) Sticky: all in one buffer
        val stickyParser = FrameParser()
        val stickyFrames = stickyParser.feed(stream)
        assertEquals(3, stickyFrames.size)
        assertArrayEquals(shortArrayOf(10, -20, 30), stickyFrames[0].decodeInt16Channels())
        assertEquals(2 to 500.toShort(), stickyFrames[1].decodeParamCommand())
        assertArrayEquals(shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE), stickyFrames[2].decodeInt16Channels())

        // 2) Byte-by-byte fragmented
        val byteParser = FrameParser()
        val collected = mutableListOf<PocketFrame>()
        for (b in stream) {
            byteParser.feed(b)?.let { collected.add(it) }
        }
        assertEquals(stickyFrames, collected)
    }

    @Test
    fun parser_recoversFromNoisePrefixRepeatedHeaderAndCorruptedChecksum() {
        val valid = FrameCodec.encodeWaveformChannels(shortArrayOf(123, -456))
        val corrupted = valid.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 0xFF).toByte() }

        val noise = byteArrayOf(0x00, 0x11, 0xAA.toByte(), 0xAA.toByte(), 0x33, 0xAA.toByte())
        val stream = noise + corrupted + byteArrayOf(0xAA.toByte()) + valid

        val parser = FrameParser()
        val frames = parser.feed(stream)

        assertEquals(1, frames.size)
        assertEquals(1, parser.checksumErrors)
        assertEquals(1, parser.framesDecoded)
        assertArrayEquals(shortArrayOf(123, -456), frames[0].decodeInt16Channels())
    }

    @Test
    fun parser_resyncsWhenFalseHeaderImmediatelyPrecedesValidFrame() {
        val valid = FrameCodec.encodeWaveformChannels(shortArrayOf(777))
        // False header 0xAA 0x55 followed immediately by the real frame starting with 0xAA 0x55
        // Here 0xAA is read as Cmd, 0x55 (85 > 32) triggers invalidLengthErrors and rescans [0xAA, 0x55]
        val stream = byteArrayOf(0xAA.toByte(), 0x55.toByte()) + valid

        val parser = FrameParser()
        val frames = parser.feed(stream)

        assertEquals(1, frames.size)
        assertEquals(1, parser.invalidLengthErrors)
        assertArrayEquals(shortArrayOf(777), frames[0].decodeInt16Channels())
    }

    @Test
    fun parser_resyncsWhenValidFrameStartsInsideCorruptedFrameBody() {
        val valid = FrameCodec.encodeWaveformChannels(shortArrayOf(42))
        // False frame claims len=2, payload accidentally contains the start of `valid` (0xAA 0x55),
        // then checksum fails on valid[2], triggering rescan that recovers `valid`.
        val fakePrefix = byteArrayOf(0xAA.toByte(), 0x55.toByte(), 0x01, 0x02)
        val stream = fakePrefix + valid

        val parser = FrameParser()
        val frames = parser.feed(stream)

        assertEquals(1, frames.size)
        assertEquals(1, parser.checksumErrors)
        assertArrayEquals(shortArrayOf(42), frames[0].decodeInt16Channels())
    }

    @Test(expected = IllegalArgumentException::class)
    fun encode_rejectsPayloadLongerThanMax() {
        FrameCodec.encode(FrameCodec.CMD_WAVEFORM_DATA, ByteArray(FrameCodec.MAX_PAYLOAD_LEN + 1))
    }
}
