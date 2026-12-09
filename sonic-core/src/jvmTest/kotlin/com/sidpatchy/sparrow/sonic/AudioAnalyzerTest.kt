package com.sidpatchy.sparrow.sonic

import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Arrays
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AudioAnalyzerTest {
    private val analyzer = AudioAnalyzer()

    @Test
    fun preservesNativePcmIdentityAndLegacyFeatures() = withDirectory { directory ->
        val rate = 16000
        val frames = 12000
        val left = ShortArray(frames) { tone(it, rate, 390.0, 12000) }
        val right = ShortArray(frames) { tone(it, rate, 1900.0, 18000) }
        val original = directory.resolve("original.wav")
        val retagged = directory.resolve("retagged.wav")
        val different = directory.resolve("different.wav")
        writeWav(original, rate, left, right)
        writeWav(retagged, rate, left, right, extraChunk = true)
        writeWav(different, rate, left, ShortArray(frames))

        val result = analyzer.analyze(original)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("pcm-v1:$rate:2:stereo\n".toByteArray(Charsets.UTF_8))
        val pcm = ByteBuffer.allocate(frames * 8).order(ByteOrder.LITTLE_ENDIAN)
        for (index in left.indices) {
            pcm.putInt(left[index].toInt() shl 16)
            pcm.putInt(right[index].toInt() shl 16)
        }
        digest.update(pcm.array())
        assertEquals("pcm-v1:${HexFormat.of().formatHex(digest.digest())}", result.audioHash)
        assertEquals(ANALYSIS_VERSION, result.version)
        assertEquals(legacyFeatures(left, rate), result.features)
        assertEquals(result.features, result.opening)
        assertEquals(result.features, result.closing)
        assertEquals(0.75, result.durationSeconds)
        assertEquals(result, analyzer.analyze(retagged))

        val altered = analyzer.analyze(different)
        assertNotEquals(result.audioHash, altered.audioHash)
        assertEquals(result.features, altered.features) // legacy features use the first channel
    }

    @Test
    fun openingAndClosingUseIndependentTenSecondWindows() = withDirectory { directory ->
        val rate = 8000
        val frames = 21 * rate + 2137
        val samples = ShortArray(frames) { index ->
            when {
                index < 10 * rate -> tone(index, rate, 100.0, 3000)
                index >= frames - 10 * rate -> tone(index, rate, 2200.0, 14000)
                else -> tone(index, rate, 650.0, 7000)
            }
        }
        val path = directory.resolve("sections.wav")
        writeWav(path, rate, samples)
        val result = analyzer.analyze(path)

        assertEquals(legacyFeatures(samples, rate), result.features)
        assertEquals(legacyFeatures(samples.copyOfRange(0, 10 * rate), rate), result.opening)
        assertEquals(legacyFeatures(samples.copyOfRange(frames - 10 * rate, frames), rate), result.closing)
        assertNotEquals(result.opening, result.closing)
        assertTrue(result.opening[5] < result.closing[5])
        assertEquals(frames.toDouble() / rate, result.durationSeconds)
    }

    @Test
    fun waveformUsesLegacyLevelsAndActualFractionalDuration() = withDirectory { directory ->
        val rate = 8000
        val samples = ShortArray(6000) { index ->
            val amplitude = when {
                index < 2000 -> 0
                index < 4000 -> 3000
                else -> 12000
            }
            (if (index % 2 == 0) amplitude else -amplitude).toShort()
        }
        val path = directory.resolve("waveform.wav")
        writeWav(path, rate, samples)
        val result = analyzer.analyze(path)

        val peaks = DoubleArray(96)
        val energy = DoubleArray(512)
        val counts = IntArray(512)
        for (index in samples.indices) {
            val sample = samples[index] / 32768.0
            val peakBin = index * peaks.size / samples.size
            val loudnessBin = index * energy.size / samples.size
            peaks[peakBin] = maxOf(peaks[peakBin], Math.abs(sample))
            energy[loudnessBin] += sample * sample
            counts[loudnessBin]++
        }
        val mean = energy.mapIndexed { bin, sum -> sum / counts[bin] }
        val reference = mean.max()
        assertEquals(peaks.map { it / peaks.max() }, result.waveformPeak)
        assertEquals(
            mean.map { Math.pow((maxOf(-35.0, 10 * Math.log10(it / reference)) + 35) / 35, 2.4) },
            result.waveformLoudness,
        )
        assertEquals(0.75, result.durationSeconds)
    }

    @Test
    fun silentAndVeryShortAudioHasFiniteWaveformAndFeatures() = withDirectory { directory ->
        val silent = directory.resolve("silence.wav")
        writeWav(silent, 8000, ShortArray(8000))
        val result = analyzer.analyze(silent)
        assertEquals(List(6) { 0.0 }, result.features)
        assertEquals(List(96) { 0.0 }, result.waveformPeak)
        assertEquals(List(512) { 0.0 }, result.waveformLoudness)

        val tiny = directory.resolve("tiny.wav")
        writeWav(tiny, 44100, shortArrayOf(12345))
        val short = analyzer.analyze(tiny)
        assertEquals(1.0 / 44100, short.durationSeconds)
        assertEquals(96, short.waveformPeak.size)
        assertEquals(512, short.waveformLoudness.size)
        assertTrue((short.features + short.waveformPeak + short.waveformLoudness).all { it.isFinite() })
        assertEquals(1.0, short.waveformPeak.max())
    }

    @Test
    fun malformedAndEmptyAudioFail() = withDirectory { directory ->
        val malformed = directory.resolve("malformed.wav")
        Files.writeString(malformed, "not an audio file")
        assertFailsWith<IOException> { analyzer.analyze(malformed) }

        val empty = directory.resolve("empty.wav")
        writeWav(empty, 8000, ShortArray(0))
        assertFailsWith<IOException> { analyzer.analyze(empty) }
    }

    @Test
    fun interruptionCancelsBlockingAnalysis() = withDirectory { directory ->
        val path = directory.resolve("interrupt.wav")
        writeWav(path, 16000, ShortArray(16000 * 120))
        val failure = AtomicReference<Throwable?>()
        val interrupted = AtomicBoolean()
        val worker = Thread {
            try {
                analyzer.analyze(path)
            } catch (e: Throwable) {
                failure.set(e)
                interrupted.set(Thread.currentThread().isInterrupted)
            }
        }
        worker.start()
        try {
            // The analyzer waits interruptibly while ffprobe/ffmpeg is running.
            val deadline = System.nanoTime() + 5_000_000_000L
            while (worker.isAlive && worker.state != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertTrue(worker.isAlive)
            worker.interrupt()
            worker.join(5000)
            assertFalse(worker.isAlive)
            assertTrue(failure.get() is InterruptedException, "Expected interruption, got ${failure.get()}")
            assertTrue(interrupted.get())
        } finally {
            worker.interrupt()
            worker.join(5000)
        }
    }

    private fun tone(index: Int, rate: Int, frequency: Double, amplitude: Int): Short =
        (Math.sin(2 * Math.PI * frequency * index / rate) * amplitude).toInt().toShort()

    private fun legacyFeatures(samples: ShortArray, rate: Int): List<Double> {
        val gains = doubleArrayOf(100.0, 400.0, 1600.0, 6400.0)
            .map { 1 - Math.exp(-2 * Math.PI * it / rate) }
        val filter = DoubleArray(4)
        val energy = DoubleArray(5)
        for (pcm in samples) {
            val sample = pcm / 32768.0
            var lower = 0.0
            for (band in filter.indices) {
                filter[band] += gains[band] * (sample - filter[band])
                val value = filter[band] - lower
                energy[band] += value * value
                lower = filter[band]
            }
            energy[4] += (sample - lower) * (sample - lower)
        }
        val total = Arrays.stream(energy).sum()
        return energy.map { Math.sqrt(it / maxOf(total, 1e-20)) } + Math.sqrt(total / samples.size)
    }

    private fun writeWav(path: Path, rate: Int, vararg channels: ShortArray, extraChunk: Boolean = false) {
        val frames = channels.first().size
        val frameBytes = channels.size * 2
        val dataBytes = frames * frameBytes
        DataOutputStream(Files.newOutputStream(path).buffered()).use { output ->
            output.writeBytes("RIFF")
            output.writeInt(Integer.reverseBytes(36 + dataBytes + if (extraChunk) 12 else 0))
            output.writeBytes("WAVEfmt ")
            output.writeInt(Integer.reverseBytes(16))
            output.writeShort(java.lang.Short.reverseBytes(1).toInt())
            output.writeShort(java.lang.Short.reverseBytes(channels.size.toShort()).toInt())
            output.writeInt(Integer.reverseBytes(rate))
            output.writeInt(Integer.reverseBytes(rate * frameBytes))
            output.writeShort(java.lang.Short.reverseBytes(frameBytes.toShort()).toInt())
            output.writeShort(java.lang.Short.reverseBytes(16).toInt())
            if (extraChunk) {
                output.writeBytes("JUNK")
                output.writeInt(Integer.reverseBytes(4))
                output.writeInt(42)
            }
            output.writeBytes("data")
            output.writeInt(Integer.reverseBytes(dataBytes))
            for (frame in 0 until frames) {
                for (channel in channels) output.writeShort(java.lang.Short.reverseBytes(channel[frame]).toInt())
            }
        }
    }

    private fun withDirectory(action: (Path) -> Unit) {
        val directory = Files.createTempDirectory("sonic-analysis-")
        try {
            action(directory)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
