package com.pocketscope.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class AcousticModemTest {

    @Test
    fun crc8ComputesKnownVectorAndDetectsSingleBitFlip() {
        // Standard CRC-8 (poly 0x07, init 0x00) of ASCII "123456789" is 0xF4
        val checkInput = "123456789".toByteArray(Charsets.US_ASCII)
        val crc = Crc8.compute(checkInput)
        assertEquals(0xF4.toByte(), crc)
        assertTrue(Crc8.verify(checkInput, crc))

        // Flip every single bit in a payload and verify CRC-8 catches 100% of them
        val data = "Hello STM32!".toByteArray(Charsets.UTF_8)
        val validCrc = Crc8.compute(data)
        for (byteIdx in data.indices) {
            for (bit in 0 until 8) {
                val corrupted = data.copyOf()
                corrupted[byteIdx] = (corrupted[byteIdx].toInt() xor (1 shl bit)).toByte()
                assertFalse(
                    "CRC-8 failed to detect flip at byte=$byteIdx bit=$bit",
                    Crc8.verify(corrupted, validCrc)
                )
            }
        }
    }

    @Test
    fun cleanChannelLoopbackWithRandomPhaseOffsetsAt40And20Bps() {
        val messages = listOf("Hello STM32!", "你好世界", "WIFI:PocketScope,12345678")
        val offsets = listOf(0, 373, 917)

        for (speed in ModemSpeed.entries) {
            val cfg = ModemConfig(speed = speed)
            for ((idx, msg) in messages.withIndex()) {
                val pcm = FskModulator.modulateText(msg, cfg)
                val leadSilence = ShortArray(offsets[idx])
                val combined = leadSilence + pcm + ShortArray(cfg.samplesPerBit)

                val demod = FskDemodulator(cfg)
                val packets = demod.process(combined)

                assertEquals("Expected 1 packet for '$msg' at $speed", 1, packets.size)
                assertTrue("CRC should pass for '$msg' at $speed", packets[0].crcOk)
                assertEquals(msg, packets[0].text)
                assertTrue("SNR should be high on clean channel", packets[0].snrDb > 15f)
            }
        }
    }

    @Test
    fun awgnNoisyChannelDecodesCleanly() {
        val cfg = ModemConfig(speed = ModemSpeed.FAST_40BPS, amplitude = 0.55)
        val message = "Hello STM32!"
        val clean = ShortArray(521) + FskModulator.modulateText(message, cfg) + ShortArray(cfg.samplesPerBit)

        // Add strong Additive White Gaussian Noise (sigma = 0.35 full-scale -> wideband SNR ~ +1 dB,
        // while narrowband Goertzel processing gain recovers > 18 dB SNR)
        val rng = Random(20261205L)
        val noiseStd = 0.35 * Short.MAX_VALUE
        val noisy = ShortArray(clean.size) { i ->
            val v = clean[i] + rng.nextGaussian() * noiseStd
            v.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }

        val demod = FskDemodulator(cfg)
        // Feed in realistic 512-sample AudioRecord chunks
        val received = mutableListOf<DecodedPacket>()
        var offset = 0
        while (offset < noisy.size) {
            val chunkLen = minOf(512, noisy.size - offset)
            val chunk = noisy.copyOfRange(offset, offset + chunkLen)
            received += demod.process(chunk)
            offset += chunkLen
        }

        assertEquals("Expected 1 packet under AWGN", 1, received.size)
        assertTrue("CRC must pass under AWGN", received[0].crcOk)
        assertEquals(message, received[0].text)
    }

    @Test
    fun corruptedPayloadBitIsRejectedByCrc8() {
        val cfg = ModemConfig(speed = ModemSpeed.FAST_40BPS)
        val frame = FskModulator.encodeText("LED:ON")
        // Flip 1 bit inside the payload (byte index 4 is first payload byte 'L')
        frame[4] = (frame[4].toInt() xor 0x04).toByte()

        val pcm = ShortArray(211) + FskModulator.modulateFrame(frame, cfg) + ShortArray(cfg.samplesPerBit)
        val demod = FskDemodulator(cfg)
        val packets = demod.process(pcm)

        assertEquals("Frame should still synchronize and complete", 1, packets.size)
        assertFalse("Corrupted payload must fail CRC-8", packets[0].crcOk)
        assertEquals(RxState.CRC_FAIL, demod.telemetry().rxState)
    }

    @Test
    fun backToBackFramesInSingleStreamBothDecode() {
        val cfg = ModemConfig(speed = ModemSpeed.FAST_40BPS)
        val pcm1 = FskModulator.modulateText("Frame-1", cfg)
        val pcm2 = FskModulator.modulateText("第二帧", cfg)
        val stream = ShortArray(199) + pcm1 + ShortArray(cfg.samplesPerBit * 2) + pcm2 + ShortArray(cfg.samplesPerBit)

        val demod = FskDemodulator(cfg)
        val packets = demod.process(stream)

        assertEquals(2, packets.size)
        assertTrue(packets[0].crcOk)
        assertEquals("Frame-1", packets[0].text)
        assertTrue(packets[1].crcOk)
        assertEquals("第二帧", packets[1].text)
    }
}
