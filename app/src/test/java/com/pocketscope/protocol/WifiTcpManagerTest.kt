package com.pocketscope.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WifiTcpManagerTest {

    @Test
    fun bidirectionalBatchedWaveformAndControlCommandsWorkOverLoopbackTcp() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort

        val connectedLatch = CountDownLatch(1)
        val rxSamplesLatch = CountDownLatch(5)
        val serverGotCmdLatch = CountDownLatch(1)

        val receivedCh0 = CopyOnWriteArrayList<Double>()
        val receivedCh1 = CopyOnWriteArrayList<Double>()
        val serverDecodedCommands = CopyOnWriteArrayList<Pair<Int, Short>>()

        val serverThread = Thread {
            server.use { srv ->
                srv.accept().use { client ->
                    // Mimic STM32 ESP8266 burst: 5 concatenated 2-channel frames (45 bytes)
                    val burst = ByteArrayOutputStream()
                    for (i in 0 until 5) {
                        val ch0 = (i * 250 - 500).toShort()
                        val ch1 = (2048 + i * 10).toShort()
                        burst.write(FrameCodec.encodeWaveformChannels(shortArrayOf(ch0, ch1)))
                    }
                    client.getOutputStream().write(burst.toByteArray())
                    client.getOutputStream().flush()

                    // Wait for control frame sent from Android client
                    val parser = FrameParser()
                    val buf = ByteArray(64)
                    val input = client.getInputStream()
                    val deadline = System.currentTimeMillis() + 3000L
                    client.soTimeout = 500
                    while (System.currentTimeMillis() < deadline && serverDecodedCommands.isEmpty()) {
                        val n = input.read(buf)
                        if (n > 0) {
                            for (frame in parser.feed(buf, 0, n)) {
                                if (frame.cmd == FrameCodec.CMD_CONTROL_PARAM) {
                                    serverDecodedCommands.add(frame.decodeParamCommand())
                                    serverGotCmdLatch.countDown()
                                }
                            }
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val manager = WifiTcpManager()
        try {
            manager.connect(
                host = "127.0.0.1",
                port = port,
                connectTimeoutMs = 2000,
                onStateChanged = { state, _ ->
                    if (state == WifiConnectionState.CONNECTED) {
                        connectedLatch.countDown()
                    }
                },
                onWaveformSample = { _, ch0, ch1, _ ->
                    receivedCh0.add(ch0)
                    receivedCh1.add(ch1)
                    rxSamplesLatch.countDown()
                },
                onStatsUpdated = {}
            )

            assertTrue("Should connect to loopback TCP server", connectedLatch.await(3, TimeUnit.SECONDS))
            assertTrue("Should receive all 5 batched STM32 waveform frames", rxSamplesLatch.await(3, TimeUnit.SECONDS))

            assertEquals(listOf(-500.0, -250.0, 0.0, 250.0, 500.0), receivedCh0.toList())
            assertEquals(listOf(2048.0, 2058.0, 2068.0, 2078.0, 2088.0), receivedCh1.toList())

            // Send LED mask control command (PE8 + PE10 ON -> 0x05)
            val txOkLatch = CountDownLatch(1)
            manager.sendParamCommand(FrameCodec.PARAM_LED_MASK, 0x05.toShort()) { ok ->
                if (ok) txOkLatch.countDown()
            }
            assertTrue("TX command should succeed", txOkLatch.await(3, TimeUnit.SECONDS))
            assertTrue("Server should decode control command", serverGotCmdLatch.await(3, TimeUnit.SECONDS))

            assertEquals(1, serverDecodedCommands.size)
            assertEquals(FrameCodec.PARAM_LED_MASK to 0x05.toShort(), serverDecodedCommands[0])
        } finally {
            manager.release()
            serverThread.join(1000)
        }
    }
}
