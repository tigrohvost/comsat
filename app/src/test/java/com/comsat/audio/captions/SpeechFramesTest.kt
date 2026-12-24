package com.comsat.audio.captions

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SpeechFramesTest {
    @Test
    fun nativeRateIsBitExactAndPartialWindowsWaitForMoreSamples() {
        val frames = SpeechFrames(16_000)
        val input = FloatArray(1_024) { (it - 512) / 512f }
        val output = mutableListOf<FloatArray>()
        frames.accept(input.copyOfRange(0, 511)) { output.add(it.copyOf()) }
        assertTrue(output.isEmpty())
        frames.accept(input.copyOfRange(511, input.size)) { output.add(it.copyOf()) }
        assertEquals(2, output.size)
        assertArrayEquals(input, output[0] + output[1], 0f)
    }

    @Test
    fun upsamplingInterpolatesAcrossBufferBoundaries() {
        val frames = SpeechFrames(8_000)
        frames.accept(floatArrayOf(-1f)) { error("Unexpected complete window") }
        var count = 0
        frames.accept(FloatArray(255) { 1f }) { block ->
            assertEquals(512, block.size)
            assertArrayEquals(floatArrayOf(-1f, -1f, 0f, 1f), block.copyOf(4), 0f)
            count++
        }
        assertEquals(1, count)
    }

    @Test
    fun packetBoundariesDoNotChangeOutputOrDriftAtFractionalRatios() {
        for (rate in listOf(8_000, 11_025, 16_000, 22_050, 44_100, 48_000)) {
            val input = FloatArray(rate * 2) { sin(2 * PI * 900 * it / rate).toFloat() }
            val expected = mutableListOf<FloatArray>()
            SpeechFrames(rate).accept(input) { expected.add(it.copyOf()) }
            val chunked = SpeechFrames(rate)
            var index = 0
            for (start in input.indices step 137) {
                chunked.accept(input.copyOfRange(start, minOf(start + 137, input.size))) {
                    assertArrayEquals("rate=$rate frame=$index", expected[index++], it, 0f)
                }
            }
            assertEquals(32_000 / 512, index)
            assertEquals(expected.size, index)
        }
    }

    @Test
    fun downsamplingKeepsSpeechAndAttenuatesHighFrequencyAliases() {
        fun power(frequency: Int): Double {
            val input = FloatArray(48_000) { sin(2 * PI * frequency * it / 48_000).toFloat() }
            var power = 0.0
            var count = 0
            SpeechFrames(48_000).accept(input) { block ->
                power += block.sumOf { it.toDouble() * it }
                count += block.size
            }
            return power / count
        }
        assertEquals(0.5, power(1_000), 0.01)
        assertTrue(power(15_000) < 0.01)
    }
}
