package org.hotwordtest

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Bounded preprocessing for the optional WAV import mode. */
internal object WavPreprocessing {
    private const val TARGET_RATE = 16000
    private const val PCM_SCALE = 32768f
    private const val RADIUS = 32
    private const val TAPS = 2 * RADIUS + 1
    private const val CUTOFF_HZ = 6800.0

    fun read(
        frameCount: Int,
        sampleRate: Int,
        channels: Int,
        outputCount: Int,
        nextSample: () -> Short
    ): FloatArray {
        val result = FloatArray(outputCount)
        val filter = if (sampleRate == TARGET_RATE) null else Downsampler(sampleRate, result)
        var outputIndex = 0

        fun accept(value: Float) {
            if (filter != null) filter.accept(value) else result[outputIndex++] = value
        }

        if (channels == 1) {
            repeat(frameCount) { accept(nextSample().toFloat() / PCM_SCALE) }
        } else {
            // A single decision for the file keeps the selected channel stable across user turns.
            val previewFrames = minOf(frameCount, 2 * sampleRate)
            val preview = ShortArray(2 * previewFrames) { nextSample() }
            val channel = cancellationChannel(preview, sampleRate)
            fun downmix(left: Short, right: Short): Float = when (channel) {
                0 -> left.toFloat() / PCM_SCALE
                1 -> right.toFloat() / PCM_SCALE
                else -> (left.toInt() + right.toInt()) / (2 * PCM_SCALE)
            }
            for (at in preview.indices step 2) accept(downmix(preview[at], preview[at + 1]))
            repeat(frameCount - previewFrames) { accept(downmix(nextSample(), nextSample())) }
        }
        filter?.finish()
        return result
    }

    /** Favor a physical channel when sustained opposing polarity would cancel the averaged signal. */
    private fun cancellationChannel(stereo: ShortArray, sampleRate: Int): Int {
        val count = stereo.size / 2
        val blockFrames = sampleRate / 5
        var activeFrames = 0
        var cancellationFrames = 0
        var leftEnergy = 0.0
        var rightEnergy = 0.0
        for (start in 0 until count step blockFrames) {
            val end = minOf(start + blockFrames, count)
            val size = end - start
            var leftSum = 0.0
            var rightSum = 0.0
            var leftSquared = 0.0
            var rightSquared = 0.0
            var product = 0.0
            for (index in start until end) {
                val left = stereo[2 * index].toDouble()
                val right = stereo[2 * index + 1].toDouble()
                leftSum += left
                rightSum += right
                leftSquared += left * left
                rightSquared += right * right
                product += left * right
            }
            val leftPower = (leftSquared - leftSum * leftSum / size).coerceAtLeast(0.0)
            val rightPower = (rightSquared - rightSum * rightSum / size).coerceAtLeast(0.0)
            val peakPower = maxOf(leftPower, rightPower)
            // An RMS below 0.001 full scale is too quiet to decide polarity.
            if (peakPower <= size * (PCM_SCALE * 0.001) * (PCM_SCALE * 0.001)) continue
            activeFrames += size
            val cross = product - leftSum * rightSum / size
            val combinedPower = (leftPower + rightPower + 2 * cross) / 4
            if (cross >= -0.8 * sqrt(leftPower * rightPower) || combinedPower > 0.25 * peakPower) continue
            cancellationFrames += size
            leftEnergy += leftPower
            rightEnergy += rightPower
        }
        if (cancellationFrames < sampleRate / 10 || cancellationFrames * 5 < activeFrames * 4) return -1
        return if (rightEnergy > leftEnergy * 1.1) 1 else 0
    }

    /** Center each low-pass FIR phase on its exact position in the input audio timeline. */
    private class Downsampler(private val rate: Int, private val output: FloatArray) {
        private val phaseCount = TARGET_RATE / gcd(rate, TARGET_RATE)
        private val phaseUnit = TARGET_RATE / phaseCount
        private val phases = Array(phaseCount) { phase -> kernel(phase.toDouble() / phaseCount) }
        private val ring = FloatArray(TAPS)
        private var frames = 0
        private var outputIndex = 0
        private var first = 0f
        private var last = 0f

        fun accept(value: Float) {
            if (frames == 0) first = value
            last = value
            ring[frames % TAPS] = value
            frames++
            while (outputIndex < output.size) {
                val position = outputIndex.toLong() * rate
                val center = (position / TARGET_RATE).toInt()
                if (center + RADIUS >= frames) break
                write(center, phases[((position % TARGET_RATE) / phaseUnit).toInt()])
            }
        }

        fun finish() {
            while (outputIndex < output.size) {
                val position = outputIndex.toLong() * rate
                write((position / TARGET_RATE).toInt(), phases[((position % TARGET_RATE) / phaseUnit).toInt()])
            }
        }

        private fun write(center: Int, weights: FloatArray) {
            val start = center - RADIUS
            var ringIndex = if (start < 0) start + TAPS else start % TAPS
            var value = 0f
            for (tap in weights.indices) {
                val source = start + tap
                val sample = when {
                    source < 0 -> first
                    source >= frames -> last
                    else -> ring[ringIndex]
                }
                value += weights[tap] * sample
                ringIndex++
                if (ringIndex == TAPS) ringIndex = 0
            }
            output[outputIndex++] = value.coerceIn(-1f, 1f)
        }

        private fun kernel(fraction: Double): FloatArray {
            val cutoff = 2 * CUTOFF_HZ / rate
            val support = RADIUS + 1.0
            val weights = DoubleArray(TAPS) { tap ->
                val delta = tap - RADIUS - fraction
                val argument = PI * cutoff * delta
                val sinc = if (argument == 0.0) 1.0 else sin(argument) / argument
                val angle = PI * delta / support
                val window = 0.42 + 0.5 * cos(angle) + 0.08 * cos(2 * angle)
                cutoff * sinc * window
            }
            val sum = weights.sum()
            return FloatArray(TAPS) { (weights[it] / sum).toFloat() }
        }

        private fun gcd(a: Int, b: Int): Int {
            var higher = a
            var lower = b
            while (lower != 0) {
                val next = higher % lower
                higher = lower
                lower = next
            }
            return higher
        }
    }
}
