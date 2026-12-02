package com.pocketscope.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Windowing functions applied before FFT to control spectral leakage.
 */
enum class WindowType {
    RECTANGULAR,
    HANN,
    HAMMING
}

/**
 * Single-sided amplitude spectrum produced by [Radix2Fft.computeSpectrum].
 */
data class SpectrumResult(
    val frequenciesHz: DoubleArray,
    val magnitudes: DoubleArray,
    val dominantFrequencyHz: Double,
    val dominantMagnitude: Double,
    val dominantBinIndex: Int,
    val interpolatedPeakFrequencyHz: Double
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SpectrumResult) return false
        return frequenciesHz.contentEquals(other.frequenciesHz) &&
            magnitudes.contentEquals(other.magnitudes) &&
            dominantFrequencyHz == other.dominantFrequencyHz &&
            dominantMagnitude == other.dominantMagnitude &&
            dominantBinIndex == other.dominantBinIndex &&
            interpolatedPeakFrequencyHz == other.interpolatedPeakFrequencyHz
    }

    override fun hashCode(): Int {
        var result = frequenciesHz.contentHashCode()
        result = 31 * result + magnitudes.contentHashCode()
        result = 31 * result + dominantFrequencyHz.hashCode()
        result = 31 * result + dominantMagnitude.hashCode()
        result = 31 * result + dominantBinIndex
        result = 31 * result + interpolatedPeakFrequencyHz.hashCode()
        return result
    }
}

/**
 * Pure Kotlin iterative Cooley-Tukey Radix-2 Decimation-in-Time FFT and spectrum analyzer.
 */
object Radix2Fft {

    fun isPowerOfTwo(n: Int): Boolean = n > 0 && (n and (n - 1)) == 0

    /**
     * Generates periodic window coefficients of length [n] suitable for FFT spectral analysis.
     */
    fun windowCoefficients(n: Int, window: WindowType): DoubleArray {
        require(n >= 1) { "Window length must be >= 1, was $n" }
        return when (window) {
            WindowType.RECTANGULAR -> DoubleArray(n) { 1.0 }
            WindowType.HANN -> DoubleArray(n) { i ->
                0.5 * (1.0 - cos(2.0 * PI * i / n))
            }
            WindowType.HAMMING -> DoubleArray(n) { i ->
                0.54 - 0.46 * cos(2.0 * PI * i / n)
            }
        }
    }

    /**
     * Computes the in-place forward Radix-2 FFT of complex vectors ([real], [imag]).
     */
    fun fft(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        require(imag.size == n) {
            "real.size ($n) must equal imag.size (${imag.size})"
        }
        require(n >= 2 && isPowerOfTwo(n)) {
            "FFT length must be a power of 2 >= 2, was $n"
        }

        // Bit-reversal permutation
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tmpR = real[i]
                real[i] = real[j]
                real[j] = tmpR

                val tmpI = imag[i]
                imag[i] = imag[j]
                imag[j] = tmpI
            }
        }

        // Iterative Cooley-Tukey butterfly stages
        var size = 2
        while (size <= n) {
            val halfSize = size ushr 1
            val angleStep = -2.0 * PI / size
            var start = 0
            while (start < n) {
                for (k in 0 until halfSize) {
                    val angle = angleStep * k
                    val wr = cos(angle)
                    val wi = sin(angle)

                    val evenIdx = start + k
                    val oddIdx = evenIdx + halfSize

                    val oddR = real[oddIdx]
                    val oddI = imag[oddIdx]

                    val tr = wr * oddR - wi * oddI
                    val ti = wr * oddI + wi * oddR

                    val evenR = real[evenIdx]
                    val evenI = imag[evenIdx]

                    real[oddIdx] = evenR - tr
                    imag[oddIdx] = evenI - ti
                    real[evenIdx] = evenR + tr
                    imag[evenIdx] = evenI + ti
                }
                start += size
            }
            size = size shl 1
        }
    }

    /**
     * Computes the in-place inverse Radix-2 FFT of complex vectors ([real], [imag]).
     */
    fun ifft(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        require(imag.size == n) {
            "real.size ($n) must equal imag.size (${imag.size})"
        }
        require(n >= 2 && isPowerOfTwo(n)) {
            "IFFT length must be a power of 2 >= 2, was $n"
        }

        for (i in 0 until n) {
            imag[i] = -imag[i]
        }

        fft(real, imag)

        val invN = 1.0 / n
        for (i in 0 until n) {
            real[i] *= invN
            imag[i] = -imag[i] * invN
        }
    }

    /**
     * Computes the single-sided amplitude spectrum (`0 .. N/2`) of real-valued [samples].
     *
     * Magnitudes are normalized by the window coherent gain so a pure sinusoid
     * `A * sin(2 * pi * f * t)` aligned with a bin yields magnitude `A`.
     */
    fun computeSpectrum(
        samples: DoubleArray,
        sampleRateHz: Double,
        window: WindowType = WindowType.HANN,
        removeDcOffset: Boolean = true
    ): SpectrumResult {
        val n = samples.size
        require(n >= 2 && isPowerOfTwo(n)) {
            "Sample count must be a power of 2 >= 2, was $n"
        }
        require(sampleRateHz > 0.0) {
            "sampleRateHz must be > 0, was $sampleRateHz"
        }

        val mean = if (removeDcOffset) {
            var sum = 0.0
            for (v in samples) sum += v
            sum / n
        } else {
            0.0
        }

        val win = windowCoefficients(n, window)
        var coherentGainSum = 0.0
        val real = DoubleArray(n)
        val imag = DoubleArray(n)
        for (i in 0 until n) {
            val w = win[i]
            coherentGainSum += w
            real[i] = (samples[i] - mean) * w
        }

        fft(real, imag)

        val half = n ushr 1
        val binCount = half + 1
        val binResolutionHz = sampleRateHz / n
        val frequenciesHz = DoubleArray(binCount)
        val magnitudes = DoubleArray(binCount)

        for (k in 0 until binCount) {
            frequenciesHz[k] = k * binResolutionHz
            val rawMag = hypot(real[k], imag[k])
            magnitudes[k] = if (k == 0 || k == half) {
                rawMag / coherentGainSum
            } else {
                2.0 * rawMag / coherentGainSum
            }
        }

        val searchStart = if (removeDcOffset) 1 else 0
        var dominantBin = 0
        var dominantMag = 0.0
        for (k in searchStart until binCount) {
            if (magnitudes[k] > dominantMag) {
                dominantMag = magnitudes[k]
                dominantBin = k
            }
        }

        val dominantFreq = if (dominantMag > 0.0) frequenciesHz[dominantBin] else 0.0
        val interpolatedFreq = if (dominantMag > 0.0 && dominantBin in 1 until half) {
            val left = magnitudes[dominantBin - 1]
            val center = magnitudes[dominantBin]
            val right = magnitudes[dominantBin + 1]
            val denom = left - 2.0 * center + right
            val delta = if (denom != 0.0) {
                (0.5 * (left - right) / denom).coerceIn(-0.5, 0.5)
            } else {
                0.0
            }
            (dominantBin + delta) * binResolutionHz
        } else {
            dominantFreq
        }

        return SpectrumResult(
            frequenciesHz = frequenciesHz,
            magnitudes = magnitudes,
            dominantFrequencyHz = dominantFreq,
            dominantMagnitude = dominantMag,
            dominantBinIndex = dominantBin,
            interpolatedPeakFrequencyHz = interpolatedFreq
        )
    }
}
