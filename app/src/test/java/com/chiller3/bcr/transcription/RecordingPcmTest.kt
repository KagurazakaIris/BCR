/*
 * SPDX-FileCopyrightText: 2026 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class RecordingPcmTest {
    @Test
    fun resamplerPassThroughIsExact() {
        val input = floatArrayOf(0.25f, -0.5f, 0.75f, -1f, 1f)
        val resampler = PcmResampler(16_000)
        val output = resampler.process(input) + resampler.flush()
        assertArrayEquals(input, output, 0f)
    }

    @Test
    fun resamplerOutputLengthMatchesDuration() {
        val cases = listOf(48_000, 44_100, 8_000, 16_000, 24_000)
        for (rate in cases) {
            val resampler = PcmResampler(rate)
            val output = resampler.process(FloatArray(rate)) + resampler.flush()
            assertEquals("rate $rate", 16_000, output.size)
        }
    }

    @Test
    fun resamplerPreservesConstantAmplitude() {
        for (rate in listOf(48_000, 44_100, 8_000, 11_025, 24_000)) {
            val resampler = PcmResampler(rate)
            val input = FloatArray(rate) { 0.5f }
            val output = resampler.process(input) + resampler.flush()
            // Ignore filter edges; the interior should track the input level closely.
            val margin = 64
            var maxError = 0f
            for (i in margin until output.size - margin) {
                maxError = maxOf(maxError, abs(output[i] - 0.5f))
            }
            assertTrue("rate $rate max error $maxError", maxError < 0.01f)
        }
    }

    @Test
    fun resamplerIsStreamingInvariant() {
        val rate = 44_100
        val input = FloatArray(rate / 2) { i ->
            (0.5 * sin(2.0 * PI * 440.0 * i / rate)).toFloat()
        }
        val whole = PcmResampler(rate).let { it.process(input) + it.flush() }

        val streaming = PcmResampler(rate)
        val pieces = ArrayList<Float>()
        var offset = 0
        val chunkSizes = intArrayOf(1, 7, 113, 1000, 4096)
        var chunkIndex = 0
        while (offset < input.size) {
            val n = minOf(chunkSizes[chunkIndex % chunkSizes.size], input.size - offset)
            pieces.addAll(streaming.process(input.copyOfRange(offset, offset + n)).toList())
            offset += n
            chunkIndex++
        }
        pieces.addAll(streaming.flush().toList())

        assertEquals(whole.size, pieces.size)
        assertArrayEquals(whole, pieces.toFloatArray(), 1e-6f)
    }

    @Test
    fun resamplerAttenuatesAboveOutputNyquist() {
        val rate = 48_000
        // 10 kHz tone cannot be represented at 16 kHz (Nyquist 8 kHz).
        val input = FloatArray(rate * 2) { i ->
            (0.8 * sin(2.0 * PI * 10_000.0 * i / rate)).toFloat()
        }
        val resampler = PcmResampler(rate)
        val output = resampler.process(input) + resampler.flush()
        val margin = 256
        var sumSquares = 0.0
        for (i in margin until output.size - margin) {
            sumSquares += output[i] * output[i]
        }
        val rms = kotlin.math.sqrt(sumSquares / (output.size - 2 * margin))
        // 0.8 amplitude sine has RMS ~0.566 before filtering.
        assertTrue("aliased RMS $rms", rms < 0.05)
    }
}
