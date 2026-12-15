package com.subnova.app.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Zero-allocation 2nd-order Butterworth high-pass filter (85 Hz @ 16 kHz).
 * Strips BGM sub-bass rumble while preserving Japanese male/female vocal fundamentals.
 */
class BiquadHighPassFilter(
    cutoffHz: Float = 85f,
    sampleRate: Int = 16000,
    q: Float = 0.70710678f
) {
    private val b0: Float
    private val b1: Float
    private val b2: Float
    private val a1: Float
    private val a2: Float
    private var z1 = 0f
    private var z2 = 0f

    init {
        val w0 = 2.0 * PI * cutoffHz / sampleRate
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * q)
        val a0 = 1.0 + alpha
        b0 = ((1.0 + cosW0) / (2.0 * a0)).toFloat()
        b1 = (-(1.0 + cosW0) / a0).toFloat()
        b2 = b0
        a1 = ((-2.0 * cosW0) / a0).toFloat()
        a2 = ((1.0 - alpha) / a0).toFloat()
    }

    fun processInPlace(samples: FloatArray, count: Int = samples.size) {
        var s1 = z1
        var s2 = z2
        for (i in 0 until count) {
            val x = samples[i]
            val y = b0 * x + s1
            s1 = b1 * x - a1 * y + s2
            s2 = b2 * x - a2 * y
            samples[i] = y
        }
        z1 = s1
        z2 = s2
    }

    fun reset() {
        z1 = 0f
        z2 = 0f
    }
}

/**
 * v7.6 Ultra-gentle noise-gated RMS AGC for AudioPlaybackCapture:
 * - noiseFloorRms = 0.015f (-36 dBFS), maxGain = 1.8f, minGain = 0.65f
 * - attackSec = 0.05f (preserves speech transients for SenseVoice Fbank), releaseSec = 0.80f (zero BGM pumping)
 */
class SoftRmsAgc(
    private val targetRms: Float = 0.08f,
    private val noiseFloorRms: Float = 0.015f,
    private val minGain: Float = 0.65f,
    private val maxGain: Float = 1.8f,
    frameDurationSec: Float = 512f / 16000f,
    attackSec: Float = 0.05f,
    releaseSec: Float = 0.80f
) {
    private val attackAlpha = 1f - exp(-frameDurationSec / attackSec)
    private val releaseAlpha = 1f - exp(-frameDurationSec / releaseSec)
    private var currentGain = 1f

    fun processInPlace(samples: FloatArray, count: Int = samples.size) {
        if (count <= 0) return
        var sumSq = 0.0
        for (i in 0 until count) {
            val v = samples[i].toDouble()
            sumSq += v * v
        }
        val rms = sqrt(sumSq / count).toFloat()
        val desiredGain = if (rms < noiseFloorRms) {
            1.0f
        } else {
            (targetRms / rms).coerceIn(minGain, maxGain)
        }

        val alpha = if (desiredGain < currentGain) attackAlpha else releaseAlpha
        val nextGain = currentGain + alpha * (desiredGain - currentGain)
        val gainStep = (nextGain - currentGain) / count

        var g = currentGain
        for (i in 0 until count) {
            val amplified = samples[i] * g
            val absV = abs(amplified)
            samples[i] = if (absV <= 0.85f) {
                amplified
            } else {
                val sign = if (amplified >= 0f) 1f else -1f
                sign * (0.85f + 0.15f * tanh(((absV - 0.85f) / 0.15f).toDouble()).toFloat())
            }
            g += gainStep
        }
        currentGain = nextGain
    }

    fun reset() {
        currentGain = 1f
    }
}

/**
 * Zero-allocation 300 ms pre-speech ring buffer (4800 samples @ 16 kHz) for energy-VAD fallback.
 */
class FloatRingBuffer(val capacity: Int = 4800) {
    private val buf = FloatArray(capacity)
    private var writePos = 0
    private var filled = 0

    fun write(src: FloatArray, count: Int = src.size) {
        if (count <= 0) return
        if (count >= capacity) {
            System.arraycopy(src, count - capacity, buf, 0, capacity)
            writePos = 0
            filled = capacity
            return
        }
        var offset = 0
        var remaining = count
        while (remaining > 0) {
            val chunk = min(remaining, capacity - writePos)
            System.arraycopy(src, offset, buf, writePos, chunk)
            writePos = (writePos + chunk) % capacity
            offset += chunk
            remaining -= chunk
        }
        filled = min(capacity, filled + count)
    }

    fun copyTo(dst: FloatArray, dstOffset: Int = 0): Int {
        if (filled == 0) return 0
        val start = if (filled < capacity) 0 else writePos
        val firstPart = min(filled, capacity - start)
        System.arraycopy(buf, start, dst, dstOffset, firstPart)
        val secondPart = filled - firstPart
        if (secondPart > 0) {
            System.arraycopy(buf, 0, dst, dstOffset + firstPart, secondPart)
        }
        return filled
    }

    fun clear() {
        writePos = 0
        filled = 0
    }
}
