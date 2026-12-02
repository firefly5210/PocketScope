package com.pocketscope.protocol

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class WifiConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR
}

data class WifiLinkStats(
    val framesReceived: Int = 0,
    val checksumErrors: Int = 0,
    val estimatedSampleRateHz: Double = 100.0,
    val lastError: String? = null
)

/**
 * Bidirectional TCP Socket client for STM32 (HX32F4) + ESP8266 SoftAP server.
 *
 * Default endpoint: `192.168.4.1:8080` (ESP8266 SoftAP `PocketScope_AP`).
 * Carries the exact PocketScope binary frame protocol (`0xAA 0x55 ... XOR`) in both directions.
 */
class WifiTcpManager(
    private val context: Context? = null
) {

    private val running = AtomicBoolean(false)
    private val txExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PocketScope-WifiTx").apply { isDaemon = true }
    }

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var outputStream: OutputStream? = null

    @Volatile
    private var rxThread: Thread? = null

    @Volatile
    var state: WifiConnectionState = WifiConnectionState.DISCONNECTED
        private set

    fun connect(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        onStateChanged: (WifiConnectionState, String?) -> Unit,
        onWaveformSample: (timestampMs: Long, ch0: Double, ch1: Double, estimatedFsHz: Double) -> Unit,
        onStatsUpdated: (WifiLinkStats) -> Unit
    ) {
        disconnect()

        val cleanHost = host.trim()
        if (cleanHost.isEmpty() || port !in 1..65535) {
            state = WifiConnectionState.ERROR
            onStateChanged(state, "IP 或端口格式无效")
            return
        }

        running.set(true)
        state = WifiConnectionState.CONNECTING
        onStateChanged(state, null)

        val thread = Thread({
            val parser = FrameParser()
            var localSocket: Socket? = null
            var windowStartMs = System.currentTimeMillis()
            var windowSamples = 0
            var estimatedFs = 100.0
            var lastStatsPublishMs = 0L

            try {
                val s = createPreferredSocket(cleanHost)
                localSocket = s
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(cleanHost, port), connectTimeoutMs)

                if (!running.get()) {
                    s.close()
                    return@Thread
                }

                socket = s
                outputStream = s.getOutputStream()
                state = WifiConnectionState.CONNECTED
                onStateChanged(state, null)

                val input = s.getInputStream()
                val buf = ByteArray(512)
                windowStartMs = System.currentTimeMillis()
                lastStatsPublishMs = windowStartMs

                while (running.get()) {
                    val read = input.read(buf)
                    if (read < 0) {
                        throw IOException("STM32 端已断开连接")
                    }
                    if (read == 0) continue

                    val nowMs = System.currentTimeMillis()
                    val frames = parser.feed(buf, 0, read)
                    for (frame in frames) {
                        if (frame.cmd == FrameCodec.CMD_WAVEFORM_DATA && frame.payload.size >= 2 && frame.payload.size % 2 == 0) {
                            val channels = frame.decodeInt16Channels()
                            val ch0 = channels[0].toDouble()
                            val ch1 = if (channels.size >= 2) channels[1].toDouble() else 0.0
                            windowSamples++
                            onWaveformSample(nowMs, ch0, ch1, estimatedFs)
                        }
                    }

                    // Measure effective sample rate over 500ms windows (accurate even with 5-frame bursts)
                    val elapsedMs = nowMs - windowStartMs
                    if (elapsedMs >= 500L) {
                        if (windowSamples > 0) {
                            val measuredFs = (windowSamples * 1000.0) / elapsedMs.toDouble()
                            estimatedFs = (0.6 * estimatedFs + 0.4 * measuredFs).coerceIn(5.0, 500.0)
                        }
                        windowStartMs = nowMs
                        windowSamples = 0
                    }

                    if (nowMs - lastStatsPublishMs >= 250L) {
                        lastStatsPublishMs = nowMs
                        onStatsUpdated(
                            WifiLinkStats(
                                framesReceived = parser.framesDecoded,
                                checksumErrors = parser.checksumErrors,
                                estimatedSampleRateHz = estimatedFs,
                                lastError = null
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    val msg = e.message ?: "TCP 连接异常"
                    state = WifiConnectionState.ERROR
                    onStatsUpdated(
                        WifiLinkStats(
                            framesReceived = parser.framesDecoded,
                            checksumErrors = parser.checksumErrors,
                            estimatedSampleRateHz = estimatedFs,
                            lastError = msg
                        )
                    )
                    onStateChanged(state, msg)
                }
            } finally {
                running.set(false)
                outputStream = null
                try {
                    localSocket?.close()
                } catch (_: IOException) {
                }
                socket = null
                if (state != WifiConnectionState.ERROR) {
                    state = WifiConnectionState.DISCONNECTED
                    onStateChanged(state, null)
                }
            }
        }, "PocketScope-WifiRx").apply { isDaemon = true }

        rxThread = thread
        thread.start()
    }

    /**
     * Encodes and transmits a `CMD_CONTROL_PARAM (0x10)` frame asynchronously.
     */
    fun sendParamCommand(
        paramId: Int,
        targetValue: Short,
        onResult: ((Boolean) -> Unit)? = null
    ) {
        val frameBytes = FrameCodec.encodeParamCommand(paramId, targetValue)
        txExecutor.execute {
            val out = outputStream
            if (out == null || state != WifiConnectionState.CONNECTED) {
                onResult?.invoke(false)
                return@execute
            }
            try {
                synchronized(out) {
                    out.write(frameBytes)
                    out.flush()
                }
                onResult?.invoke(true)
            } catch (_: IOException) {
                onResult?.invoke(false)
            }
        }
    }

    fun disconnect() {
        running.set(false)
        outputStream = null
        try {
            socket?.close()
        } catch (_: IOException) {
        }
        socket = null
        rxThread = null
        state = WifiConnectionState.DISCONNECTED
    }

    /**
     * When connecting to a local LAN/SoftAP IP (e.g. ESP8266 192.168.4.1 with no internet),
     * Android may route plain `Socket()` over cellular 4G/5G. Binding the socket directly to a
     * Wi-Fi [Network] fixes this — BUT only when that Wi-Fi interface's own subnet actually
     * contains [host]. If the phone itself is hosting a hotspot (`wlan2`, e.g. 192.168.213.x)
     * while `wlan0` is on campus Wi-Fi (10.150.x.x), we must NOT bind to `wlan0` and instead
     * use a plain `Socket()` so the kernel routes straight out the hotspot interface.
     */
    @Suppress("DEPRECATION")
    private fun createPreferredSocket(host: String): Socket {
        val ctx = context?.applicationContext ?: return Socket()
        if (host == "127.0.0.1" || host.equals("localhost", ignoreCase = true)) {
            return Socket()
        }
        return try {
            val targetAddr = InetAddress.getByName(host)
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val matchingWifiNetwork: Network? = cm?.allNetworks?.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net)
                if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    return@firstOrNull false
                }
                val lp = cm.getLinkProperties(net) ?: return@firstOrNull false
                lp.linkAddresses.any { linkAddr ->
                    isSameIpv4Subnet(linkAddr.address, linkAddr.prefixLength, targetAddr)
                }
            }
            matchingWifiNetwork?.socketFactory?.createSocket() ?: Socket()
        } catch (_: Throwable) {
            Socket()
        }
    }

    private fun isSameIpv4Subnet(
        localAddr: InetAddress,
        prefixLength: Int,
        targetAddr: InetAddress
    ): Boolean {
        if (localAddr !is Inet4Address || targetAddr !is Inet4Address) return false
        if (prefixLength !in 1..32) return false
        val mask = (-1 shl (32 - prefixLength))
        val localInt = ipv4ToInt(localAddr.address)
        val targetInt = ipv4ToInt(targetAddr.address)
        return (localInt and mask) == (targetInt and mask)
    }

    private fun ipv4ToInt(bytes: ByteArray): Int {
        return ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
    }

    fun release() {
        disconnect()
        txExecutor.shutdownNow()
    }

    companion object {
        const val DEFAULT_HOST = "192.168.4.1"
        const val DEFAULT_PORT = 8080
        const val DEFAULT_CONNECT_TIMEOUT_MS = 4000
    }
}
