package com.comsat.audio.captions

import kotlin.math.PI
import kotlin.math.sqrt
import kotlin.math.tan

/** Continuous mono PCM to Silero frames. The callback consumes the reused buffer synchronously. */
internal class SpeechFrames(val inputRate: Int) {
    companion object {
        const val RATE = 16_000
        const val WINDOW = 512
    }

    init {
        require(inputRate > 0)
    }

    private val window = FloatArray(WINDOW)
    private var filled = 0
    private var previous = 0f
    private var started = false
    private var phase = inputRate
    private val filter = if (inputRate > RATE) LowPass(inputRate) else null

    fun accept(samples: FloatArray, consume: (FloatArray) -> Unit) {
        for (sample in samples) {
            val current = filter?.process(sample) ?: sample
            if (!started) {
                previous = current
                started = true
            }
            // Integer phase avoids clock drift for non-integral ratios like 22050:16000.
            // A source interval spans RATE ticks, an output interval spans inputRate ticks.
            while (phase <= RATE) {
                window[filled++] = if (phase == RATE) current
                    else previous + (current - previous) * (phase.toFloat() / RATE)
                if (filled == WINDOW) {
                    filled = 0
                    consume(window)
                }
                phase += inputRate
            }
            phase -= RATE
            previous = current
        }
    }

    /** Second-order Butterworth at 6 kHz reduces folded radio hiss when downsampling. */
    private class LowPass(rate: Int) {
        private val k = tan(PI * 6_000 / rate)
        private val norm = 1 / (1 + sqrt(2.0) * k + k * k)
        private val b = (k * k * norm).toFloat()
        private val a1 = (2 * (k * k - 1) * norm).toFloat()
        private val a2 = ((1 - sqrt(2.0) * k + k * k) * norm).toFloat()
        private var z1 = 0f
        private var z2 = 0f

        fun process(x: Float): Float {
            val bx = b * x
            val y = bx + z1
            z1 = 2 * bx - a1 * y + z2
            z2 = bx - a2 * y
            return y
        }
    }
}
