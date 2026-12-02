package com.pocketscope.data

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Available Phase 1 signal channels: built-in phone sensors plus a deterministic
 * multi-tone test generator for instant DSP & FFT verification.
 */
enum class SignalSource(
    val label: String,
    val unit: String,
    val androidSensorType: Int?
) {
    ACCEL_Z("加速度 Z", "m/s²", Sensor.TYPE_ACCELEROMETER),
    ACCEL_X("加速度 X", "m/s²", Sensor.TYPE_ACCELEROMETER),
    ACCEL_Y("加速度 Y", "m/s²", Sensor.TYPE_ACCELEROMETER),
    ACCEL_MAG("加速度模长", "m/s²", Sensor.TYPE_ACCELEROMETER),
    GYRO_Z("陀螺仪 Z", "rad/s", Sensor.TYPE_GYROSCOPE),
    SIMULATED("模拟双频", "V", null),
    STM32_WIFI("STM32 Wi-Fi", "mV", null)
}

/**
 * Streams real-time samples from Android hardware sensors or the built-in simulated signal generator.
 */
class SensorDataSource(context: Context) {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private var handlerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var activeListener: SensorEventListener? = null
    private var simulatorRunnable: Runnable? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    fun isSensorAvailable(source: SignalSource): Boolean {
        val type = source.androidSensorType ?: return true
        return sensorManager.getDefaultSensor(type) != null
    }

    /**
     * Starts streaming [source] samples to [onSample] on a background handler thread.
     *
     * @return `true` if started successfully, `false` if the requested hardware sensor is unavailable.
     */
    fun start(
        source: SignalSource,
        targetPeriodUs: Int = DEFAULT_PERIOD_US,
        onSample: (timestampMs: Long, value: Double, estimatedSampleRateHz: Double) -> Unit
    ): Boolean {
        stop()

        val thread = HandlerThread("PocketScope-Sensor").apply { start() }
        val handler = Handler(thread.looper)
        handlerThread = thread
        workerHandler = handler

        val sensorType = source.androidSensorType
        if (source == SignalSource.STM32_WIFI) {
            // External TCP stream feeds samples via WifiTcpManager instead of local sensors.
            stop()
            return true
        }
        if (sensorType == null) {
            isRunning = true
            startSimulator(handler, onSample)
            return true
        }

        val sensor = sensorManager.getDefaultSensor(sensorType)
        if (sensor == null) {
            stop()
            return false
        }

        var lastEventNs = -1L
        var estimatedFs = 1_000_000.0 / targetPeriodUs

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val nowNs = event.timestamp
                if (lastEventNs > 0L) {
                    val dtNs = nowNs - lastEventNs
                    if (dtNs in 1_000_000L..1_000_000_000L) { // 1 Hz .. 1000 Hz sanity clamp
                        val instantFs = 1_000_000_000.0 / dtNs.toDouble()
                        estimatedFs = 0.85 * estimatedFs + 0.15 * instantFs
                    }
                }
                lastEventNs = nowNs

                val v = event.values
                val sample = when (source) {
                    SignalSource.ACCEL_X -> v[0].toDouble()
                    SignalSource.ACCEL_Y -> v[1].toDouble()
                    SignalSource.ACCEL_Z -> v[2].toDouble()
                    SignalSource.ACCEL_MAG -> {
                        val x = v[0].toDouble()
                        val y = v[1].toDouble()
                        val z = v[2].toDouble()
                        sqrt(x * x + y * y + z * z)
                    }
                    SignalSource.GYRO_Z -> v[2].toDouble()
                    SignalSource.SIMULATED, SignalSource.STM32_WIFI -> 0.0
                }

                onSample(System.currentTimeMillis(), sample, estimatedFs)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        val registered = sensorManager.registerListener(listener, sensor, targetPeriodUs, handler)
        if (!registered) {
            stop()
            return false
        }

        activeListener = listener
        isRunning = true
        return true
    }

    private fun startSimulator(
        handler: Handler,
        onSample: (timestampMs: Long, value: Double, estimatedSampleRateHz: Double) -> Unit
    ) {
        val sampleRateHz = SIMULATED_SAMPLE_RATE_HZ
        val periodMs = (1000.0 / sampleRateHz).toLong()
        var sampleIndex = 0L
        val rng = Random(42)

        val task = object : Runnable {
            override fun run() {
                if (!isRunning) return
                val t = sampleIndex / sampleRateHz
                // 3.5 Hz main signal + 24 Hz high-frequency interference + light white noise
                val lowFreq = 2.2 * sin(2.0 * PI * 3.5 * t)
                val highFreq = 0.75 * sin(2.0 * PI * 24.0 * t)
                val noise = (rng.nextDouble() - 0.5) * 0.45
                val value = lowFreq + highFreq + noise

                sampleIndex++
                onSample(System.currentTimeMillis(), value, sampleRateHz)
                handler.postDelayed(this, periodMs)
            }
        }
        simulatorRunnable = task
        handler.post(task)
    }

    fun stop() {
        isRunning = false
        activeListener?.let { sensorManager.unregisterListener(it) }
        activeListener = null

        simulatorRunnable?.let { workerHandler?.removeCallbacks(it) }
        simulatorRunnable = null

        workerHandler = null
        handlerThread?.quitSafely()
        handlerThread = null
    }

    companion object {
        const val DEFAULT_PERIOD_US = 10_000 // Request ~100 Hz (within standard non-privileged limit)
        const val SIMULATED_SAMPLE_RATE_HZ = 100.0
    }
}
