/*
 * SPDX-FileCopyrightText: 2026 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

object RecordingPcm {
    const val SAMPLE_RATE = 16_000

    private const val CHUNK_SECONDS = 15
    internal const val CHUNK_SAMPLES = SAMPLE_RATE * CHUNK_SECONDS
    private const val CODEC_TIMEOUT_US = 10_000L
    private const val CODEC_STALL_TIMEOUT_NS = 10_000_000_000L
    private const val COPY_BUFFER_SIZE = 64 * 1024

    // BCR's WaveContainer writes a fixed canonical PCM16 header.
    private const val WAV_HEADER_SIZE = 44
    private const val WAV_READ_CHUNK_SIZE = 32 * 1024

    /**
     * Decode an audio recording and deliver mono 16 kHz PCM as bounded chunks. The final chunk may
     * be shorter (or equal to) [CHUNK_SAMPLES]. Samples are clamped to [-1, 1].
     *
     * Throws [InterruptedIOException] if [cancelled] returns true.
     */
    fun read(
        context: Context,
        uri: Uri,
        cancelled: () -> Boolean,
        onProgress: (decodedSamples: Long, totalSamples: Long?) -> Unit = { _, _ -> },
        onChunk: (FloatArray) -> Unit,
    ) {
        checkCancelled(cancelled)
        var totalSamples: Long? = null
        val sink = ChunkSink(
            onChunk = onChunk,
            onProgress = { decoded -> onProgress(decoded, totalSamples) },
        )
        val seekable = openSeekable(context, uri, cancelled)
        try {
            val fd = seekable.pfd.fileDescriptor
            val waveHeader = readBcrWaveHeader(fd)
            if (waveHeader != null) {
                totalSamples = totalSamplesForWave(
                    waveHeader.dataSize,
                    waveHeader.blockAlign,
                    waveHeader.sampleRate,
                )
                onProgress(sink.totalSamples, totalSamples)
                decodeWave(fd, waveHeader, cancelled, sink)
            } else {
                decodeWithMedia(fd, cancelled, sink) { total ->
                    totalSamples = total
                    onProgress(sink.totalSamples, totalSamples)
                }
            }
        } finally {
            closeQuietly(seekable.pfd)
        }
        if (sink.totalSamples == 0L) {
            throw IOException("No audio decoded")
        }
        onProgress(sink.totalSamples, totalSamples)
        sink.finish()
    }

    internal fun totalSamplesForWave(dataSize: Long, blockAlign: Int, sampleRate: Int): Long? {
        if (dataSize <= 0L || blockAlign <= 0 || sampleRate <= 0) return null
        val frames = dataSize / blockAlign
        if (frames <= 0L) return null
        return frames * SAMPLE_RATE / sampleRate
    }

    internal fun totalSamplesForDuration(durationUs: Long): Long? {
        if (durationUs <= 0L) return null
        return durationUs * SAMPLE_RATE / 1_000_000L
    }

    internal fun chunkCount(totalSamples: Long?): Int? {
        if (totalSamples == null || totalSamples <= 0L) return null
        return ((totalSamples + CHUNK_SAMPLES - 1L) / CHUNK_SAMPLES).toInt().coerceAtLeast(1)
    }

    private data class Opened(
        val pfd: ParcelFileDescriptor,
    )

    private fun openSeekable(context: Context, uri: Uri, cancelled: () -> Boolean): Opened {
        checkCancelled(cancelled)
        val original = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("Failed to open recording")

        var originalOwned = true
        try {
            if (isSeekable(original.fileDescriptor)) {
                seekToStart(original.fileDescriptor)
                originalOwned = false
                return Opened(original)
            }

            // Some SAF providers expose non-seekable pipes. MediaExtractor and the WAV reader need
            // random access, so spool the stream to an already-unlinked temporary file. Keeping the
            // read/write PFD open preserves the inode, and no named copy remains if the process dies.
            val temp = File.createTempFile("recording-", ".tmp", context.cacheDir)
            var tempPfd: ParcelFileDescriptor? = null
            var unlinked = false
            try {
                val pfd = ParcelFileDescriptor.open(
                    temp,
                    ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE,
                )
                tempPfd = pfd

                try {
                    Os.remove(temp.path)
                    unlinked = true
                } catch (e: ErrnoException) {
                    throw IOException("Failed to unlink temporary recording", e)
                }

                val input = try {
                    ParcelFileDescriptor.AutoCloseInputStream(original)
                } catch (e: Exception) {
                    closeQuietly(original)
                    throw e
                }
                originalOwned = false

                input.use { stream ->
                    val dup = pfd.dup()
                    val output = try {
                        ParcelFileDescriptor.AutoCloseOutputStream(dup)
                    } catch (e: Exception) {
                        closeQuietly(dup)
                        throw e
                    }
                    output.use { out ->
                        val buffer = ByteArray(COPY_BUFFER_SIZE)
                        while (true) {
                            checkCancelled(cancelled)
                            val n = stream.read(buffer)
                            if (n < 0) {
                                break
                            }
                            if (n > 0) {
                                out.write(buffer, 0, n)
                            }
                        }
                    }
                }

                try {
                    Os.lseek(pfd.fileDescriptor, 0, OsConstants.SEEK_SET)
                } catch (e: ErrnoException) {
                    throw IOException("Failed to seek temporary recording", e)
                }

                tempPfd = null
                return Opened(pfd)
            } finally {
                tempPfd?.let { closeQuietly(it) }
                if (!unlinked) {
                    try {
                        temp.delete()
                    } catch (_: SecurityException) {
                    }
                }
            }
        } finally {
            if (originalOwned) {
                closeQuietly(original)
            }
        }
    }

    private fun closeQuietly(pfd: ParcelFileDescriptor) {
        try {
            pfd.close()
        } catch (_: IOException) {
        }
    }

    private fun isSeekable(fd: FileDescriptor): Boolean {
        return try {
            Os.lseek(fd, 0, OsConstants.SEEK_CUR)
            true
        } catch (_: ErrnoException) {
            false
        }
    }

    private fun seekToStart(fd: FileDescriptor) {
        try {
            Os.lseek(fd, 0, OsConstants.SEEK_SET)
        } catch (e: ErrnoException) {
            throw IOException("Failed to seek recording", e)
        }
    }

    private fun readFd(fd: FileDescriptor, buffer: ByteArray, offset: Int, length: Int): Int {
        while (true) {
            try {
                return Os.read(fd, buffer, offset, length)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) {
                    continue
                }
                throw IOException("Failed to read recording", e)
            }
        }
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled()) {
            throw InterruptedIOException("Recording decoding cancelled")
        }
    }

    private class ChunkSink(
        private val onChunk: (FloatArray) -> Unit,
        private val onProgress: (Long) -> Unit,
    ) {
        private val buffer = FloatArray(CHUNK_SAMPLES)
        private var size = 0
        var totalSamples = 0L
            private set

        fun write(samples: FloatArray) {
            totalSamples += samples.size
            for (sample in samples) {
                val value = if (sample.isFinite()) sample.coerceIn(-1f, 1f) else 0f
                buffer[size++] = value
                if (size == buffer.size) {
                    onChunk(buffer.copyOf())
                    size = 0
                }
            }
            onProgress(totalSamples)
        }

        fun finish() {
            if (size > 0) {
                onChunk(buffer.copyOf(size))
                size = 0
            }
        }
    }

    private data class BcrWaveHeader(
        val channels: Int,
        val sampleRate: Int,
        val blockAlign: Int,
        val dataSize: Long,
    )

    private fun readBcrWaveHeader(fd: FileDescriptor): BcrWaveHeader? {
        val header = ByteArray(WAV_HEADER_SIZE)
        seekToStart(fd)
        try {
            var total = 0
            while (total < header.size) {
                val n = readFd(fd, header, total, header.size - total)
                if (n <= 0) {
                    break
                }
                total += n
            }
            if (total < header.size) {
                return null
            }
        } finally {
            try {
                Os.lseek(fd, 0, OsConstants.SEEK_SET)
            } catch (_: ErrnoException) {
            }
        }

        if (!isTag(header, 0, "RIFF") || !isTag(header, 8, "WAVE") ||
            !isTag(header, 12, "fmt ") || !isTag(header, 36, "data")
        ) {
            return null
        }
        if (readU32(header, 16) != 16L || readU16(header, 20) != 1) {
            return null
        }
        val channels = readU16(header, 22)
        val sampleRate = readU32(header, 24)
        val blockAlign = readU16(header, 32)
        val bitsPerSample = readU16(header, 34)
        val dataSize = readU32(header, 40)
        if (channels !in 1..8 || sampleRate < 1L || sampleRate > Int.MAX_VALUE.toLong()) {
            return null
        }
        if (bitsPerSample != 16 || blockAlign != channels * 2) {
            return null
        }
        if (dataSize != 0L && dataSize % blockAlign != 0L) {
            return null
        }
        return BcrWaveHeader(channels, sampleRate.toInt(), blockAlign, dataSize)
    }

    private fun decodeWave(
        fd: FileDescriptor,
        header: BcrWaveHeader,
        cancelled: () -> Boolean,
        sink: ChunkSink,
    ) {
        try {
            Os.lseek(fd, WAV_HEADER_SIZE.toLong(), OsConstants.SEEK_SET)
        } catch (e: ErrnoException) {
            throw IOException("Failed to seek WAV data", e)
        }

        val frameBytes = header.blockAlign
        val maxFrames = max(1, WAV_READ_CHUNK_SIZE / frameBytes)
        val readBuffer = ByteArray(maxFrames * frameBytes)
        val mono = FloatArray(maxFrames)
        val resampler = PcmResampler(header.sampleRate, SAMPLE_RATE)
        // BCR writes 0 for the data size when the recording is too large for a 32-bit size field.
        var remaining = if (header.dataSize == 0L) -1L else header.dataSize

        while (true) {
            checkCancelled(cancelled)
            val want = if (remaining < 0L) {
                readBuffer.size
            } else {
                min(readBuffer.size.toLong(), remaining).toInt()
            }
            if (want == 0) {
                break
            }

            var filled = 0
            while (filled < want) {
                checkCancelled(cancelled)
                val n = readFd(fd, readBuffer, filled, want - filled)
                if (n <= 0) {
                    break
                }
                filled += n
            }
            if (filled == 0) {
                if (remaining > 0L) {
                    throw IOException("Truncated WAV data")
                }
                break
            }
            val eof = filled < want
            if ((eof && remaining > 0L) || filled % frameBytes != 0) {
                throw IOException("Truncated WAV data")
            }

            val frames = filled / frameBytes
            for (frame in 0 until frames) {
                var sum = 0f
                val frameOffset = frame * frameBytes
                for (channel in 0 until header.channels) {
                    val sample = readU16(readBuffer, frameOffset + channel * 2)
                        .toShort()
                        .toFloat() / 32768f
                    sum += sample
                }
                mono[frame] = sum / header.channels
            }
            val chunk = if (frames == mono.size) mono else mono.copyOf(frames)
            sink.write(resampler.process(chunk))

            if (remaining > 0L) {
                remaining -= filled
            }
            if (eof) {
                break
            }
        }

        sink.write(resampler.flush())
    }

    private fun decodeWithMedia(
        fd: FileDescriptor,
        cancelled: () -> Boolean,
        sink: ChunkSink,
        onTotalSamples: (Long?) -> Unit,
    ) {
        seekToStart(fd)
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(fd)

            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i
                    trackFormat = format
                    break
                }
            }
            val format = trackFormat
            if (trackIndex < 0 || format == null) {
                throw IOException("No audio track found")
            }
            val durationUs = try {
                if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else -1L
            } catch (_: Exception) {
                -1L
            }
            onTotalSamples(totalSamplesForDuration(durationUs))
            extractor.selectTrack(trackIndex)

            decodeTrack(extractor, format, cancelled, sink)
        } finally {
            extractor.release()
        }
    }

    private fun decodeTrack(
        extractor: MediaExtractor,
        format: MediaFormat,
        cancelled: () -> Boolean,
        sink: ChunkSink,
    ) {
        val mime = format.getString(MediaFormat.KEY_MIME)
            ?: throw IOException("Audio track has no MIME type")
        val codec = MediaCodec.createDecoderByType(mime)
        var inputDone = false
        var outputDone = false
        try {
            codec.configure(format, null, null, 0)
            codec.start()

            var sampleRate = format.integerOrDefault(MediaFormat.KEY_SAMPLE_RATE, SAMPLE_RATE)
            var channels = format.integerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 1)
            var encoding = format.integerOrDefault(
                MediaFormat.KEY_PCM_ENCODING,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            var resampler: PcmResampler? = null
            var resamplerRate = -1
            var resamplerChannels = -1
            var resamplerEncoding = -1

            fun ensureResampler() {
                if (resampler == null || resamplerRate != sampleRate ||
                    resamplerChannels != channels || resamplerEncoding != encoding
                ) {
                    resampler?.let { old ->
                        sink.write(old.flush())
                    }
                    resampler = PcmResampler(sampleRate, SAMPLE_RATE)
                    resamplerRate = sampleRate
                    resamplerChannels = channels
                    resamplerEncoding = encoding
                }
            }

            val info = MediaCodec.BufferInfo()
            var lastProgressNanos = System.nanoTime()
            while (!outputDone) {
                checkCancelled(cancelled)
                var progressed = false

                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inIndex)
                            ?: throw IOException("No codec input buffer")
                        inputBuffer.clear()
                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(
                                inIndex,
                                0,
                                0,
                                0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            val timeUs = extractor.sampleTime
                            codec.queueInputBuffer(inIndex, 0, sampleSize, timeUs, 0)
                            extractor.advance()
                        }
                        progressed = true
                    }
                }

                while (true) {
                    checkCancelled(cancelled)
                    val timeout = if (inputDone) CODEC_TIMEOUT_US else 0L
                    val outIndex = codec.dequeueOutputBuffer(info, timeout)
                    if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break
                    } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val outFormat = codec.outputFormat
                        sampleRate = outFormat.integerOrDefault(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                        channels = outFormat.integerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, channels)
                        encoding = outFormat.integerOrDefault(MediaFormat.KEY_PCM_ENCODING, encoding)
                        progressed = true
                        continue
                    } else if (outIndex < 0) {
                        throw IOException("Unexpected codec output buffer index")
                    }

                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val config = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    var mono: FloatArray? = null
                    if (info.size > 0 && !config) {
                        val outBuffer = codec.getOutputBuffer(outIndex)
                        if (outBuffer != null) {
                            outBuffer.position(info.offset)
                            outBuffer.limit(info.offset + info.size)
                            mono = decodePcmBuffer(outBuffer, channels, encoding)
                        }
                    }
                    // Free the codec buffer before resampling or invoking the callback.
                    codec.releaseOutputBuffer(outIndex, false)
                    if (mono != null && mono.isNotEmpty()) {
                        ensureResampler()
                        sink.write(resampler!!.process(mono))
                    }
                    progressed = true
                    if (eos) {
                        outputDone = true
                        break
                    }
                }

                if (progressed) {
                    lastProgressNanos = System.nanoTime()
                } else if (System.nanoTime() - lastProgressNanos > CODEC_STALL_TIMEOUT_NS) {
                    throw IOException("MediaCodec stalled while decoding")
                }
            }

            resampler?.let { sink.write(it.flush()) }
        } finally {
            try {
                codec.stop()
            } catch (_: Exception) {
            }
            codec.release()
        }
    }

    private fun MediaFormat.integerOrDefault(key: String, default: Int): Int {
        return if (containsKey(key)) {
            try {
                getInteger(key)
            } catch (_: ClassCastException) {
                default
            }
        } else {
            default
        }
    }

    private fun decodePcmBuffer(
        buffer: ByteBuffer,
        channels: Int,
        encoding: Int,
    ): FloatArray {
        if (channels <= 0) {
            throw IOException("Invalid channel count")
        }
        val bytesPerSample = when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_16BIT -> 2
            21 -> 3 // ENCODING_PCM_24BIT_PACKED
            22 -> 4 // ENCODING_PCM_32BIT
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> throw IOException("Unsupported PCM encoding")
        }
        val frameBytes = bytesPerSample * channels
        val frames = buffer.remaining() / frameBytes
        if (frames <= 0) {
            return FloatArray(0)
        }
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(frames)
        for (frame in 0 until frames) {
            var sum = 0f
            for (ch in 0 until channels) {
                val value = when (encoding) {
                    AudioFormat.ENCODING_PCM_8BIT -> {
                        val b = buffer.get().toInt() and 0xff
                        (b - 128) / 128f
                    }
                    AudioFormat.ENCODING_PCM_16BIT -> buffer.short.toFloat() / 32768f
                    21 -> {
                        val b0 = buffer.get().toInt() and 0xff
                        val b1 = buffer.get().toInt() and 0xff
                        val b2 = buffer.get().toInt() and 0xff
                        var v = b0 or (b1 shl 8) or (b2 shl 16)
                        if ((v and 0x800000) != 0) {
                            v = v or -0x1000000
                        }
                        v / 8388608f
                    }
                    AudioFormat.ENCODING_PCM_FLOAT -> Float.fromBits(buffer.int)
                    else -> buffer.int.toFloat() / 2147483648f
                }
                sum += value
            }
            out[frame] = sum / channels
        }
        return out
    }

    private fun isTag(buffer: ByteArray, offset: Int, tag: String): Boolean {
        if (buffer.size < offset + tag.length) {
            return false
        }
        for (i in tag.indices) {
            if (buffer[offset + i] != tag[i].code.toByte()) {
                return false
            }
        }
        return true
    }

    private fun readU16(buffer: ByteArray, offset: Int): Int {
        return (buffer[offset].toInt() and 0xff) or
            ((buffer[offset + 1].toInt() and 0xff) shl 8)
    }

    private fun readU32(buffer: ByteArray, offset: Int): Long {
        return (buffer[offset].toLong() and 0xffL) or
            ((buffer[offset + 1].toLong() and 0xffL) shl 8) or
            ((buffer[offset + 2].toLong() and 0xffL) shl 16) or
            ((buffer[offset + 3].toLong() and 0xffL) shl 24)
    }
}

/**
 * Streaming band-limited resampler for mono PCM. Uses a windowed-sinc low-pass kernel with
 * zero-padding at the start and end of the stream.
 */
internal class PcmResampler(
    private val inSampleRate: Int,
    private val outSampleRate: Int = RecordingPcm.SAMPLE_RATE,
) {
    private val passthrough = inSampleRate == outSampleRate
    private val ratio = inSampleRate.toDouble() / outSampleRate
    private val cutoff = min(1.0, outSampleRate.toDouble() / inSampleRate)
    private val radius = ceil(16.0 / cutoff).toInt()
    private val kernel: DoubleArray

    private var samples = FloatArray(0)
    private var length = 0
    private var baseIndex = 0L
    private var inputEnd = 0L
    private var nextOutput = 0L
    private var flushed = false

    init {
        require(inSampleRate > 0) { "Invalid input sample rate: $inSampleRate" }
        require(outSampleRate > 0) { "Invalid output sample rate: $outSampleRate" }
        if (passthrough) {
            kernel = DoubleArray(0)
        } else {
            kernel = DoubleArray(TABLE_SIZE + 1)
            for (i in 0..TABLE_SIZE) {
                val d = i.toDouble() / TABLE_SIZE * radius
                val x = cutoff * d
                val sinc = if (abs(x) < 1e-12) {
                    1.0
                } else {
                    sin(PI * x) / (PI * x)
                }
                val u = d / radius
                val w = if (u >= 1.0) {
                    0.0
                } else {
                    0.42 + 0.5 * cos(PI * u) + 0.08 * cos(2.0 * PI * u)
                }
                kernel[i] = cutoff * sinc * w
            }
        }
    }

    fun process(input: FloatArray): FloatArray {
        check(!flushed) { "Resampler already flushed" }
        if (input.isEmpty()) {
            return FloatArray(0)
        }
        if (passthrough) {
            inputEnd += input.size
            return input.copyOf()
        }
        append(input)
        inputEnd += input.size
        return emit(final = false)
    }

    fun flush(): FloatArray {
        if (flushed) {
            return FloatArray(0)
        }
        flushed = true
        if (passthrough) {
            return FloatArray(0)
        }

        // Append zero history for the filter lookahead at the end of the stream.
        val padding = radius + 2
        val zeros = FloatArray(padding)
        append(zeros)
        val output = emit(final = true)
        samples = FloatArray(0)
        length = 0
        baseIndex = inputEnd
        return output
    }

    private fun append(data: FloatArray) {
        if (length + data.size > samples.size) {
            val newSize = max(samples.size * 2, length + data.size)
            samples = samples.copyOf(newSize)
        }
        data.copyInto(samples, length)
        length += data.size
    }

    private fun emit(final: Boolean): FloatArray {
        val builder = FloatBuilder()
        while (true) {
            val t = nextOutput * ratio
            if (final) {
                if (t >= inputEnd) {
                    break
                }
            } else {
                val maxNeeded = floor(t + radius).toLong()
                if (maxNeeded > baseIndex + length - 1) {
                    break
                }
            }

            val kMin = ceil(t - radius).toLong()
            val kMax = floor(t + radius).toLong()
            var sum = 0.0
            val availableEnd = baseIndex + length
            for (k in kMin..kMax) {
                if (k < baseIndex || k >= availableEnd) {
                    continue
                }
                val index = (k - baseIndex).toInt()
                sum += samples[index] * weight(k - t)
            }
            builder.add(sum.toFloat())
            nextOutput++
        }
        compact()
        return builder.toArray()
    }

    private fun weight(d: Double): Double {
        val ad = abs(d)
        if (ad >= radius) {
            return 0.0
        }
        val pos = ad / radius * TABLE_SIZE
        val index = pos.toInt()
        if (index >= TABLE_SIZE) {
            return kernel[TABLE_SIZE]
        }
        val frac = pos - index
        return kernel[index] + (kernel[index + 1] - kernel[index]) * frac
    }

    private fun compact() {
        val nextT = nextOutput * ratio
        val keepFrom = floor(nextT - radius).toLong()
        if (keepFrom > baseIndex) {
            val drop = min(keepFrom - baseIndex, length.toLong()).toInt()
            if (drop > 0) {
                samples.copyInto(samples, 0, drop, length)
                length -= drop
                baseIndex += drop
            }
        }
        if (length == 0 && samples.size > 64 * 1024) {
            samples = FloatArray(0)
        }
    }

    private class FloatBuilder {
        private var data = FloatArray(1024)
        private var size = 0

        fun add(value: Float) {
            if (size == data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = value
        }

        fun toArray(): FloatArray = data.copyOf(size)
    }

    private companion object {
        const val TABLE_SIZE = 4096
    }
}
