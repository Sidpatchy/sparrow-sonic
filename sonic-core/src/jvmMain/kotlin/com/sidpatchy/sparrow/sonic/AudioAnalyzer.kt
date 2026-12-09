package com.sidpatchy.sparrow.sonic

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Arrays
import java.util.HexFormat
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * CPU-only, blocking analysis of the first audio stream in a local file.
 *
 * Requires ffprobe and ffmpeg on PATH. Identity and whole-track features use
 * the legacy native-rate, native-channel-order signed 32-bit PCM algorithm.
 * Opening and closing use the same features on the first and last ten seconds
 * (at most eight million frames each), with independent filter state.
 *
 * Waveforms use the legacy 8 kHz mono signed 16-bit PCM and relative level
 * scaling, but bin by actual decoded duration rather than integer catalog
 * seconds. Very short clips that produce no resampled audio use native first-
 * channel samples instead. The analyzer does not buffer the entire track.
 */
class AudioAnalyzer {
    @Throws(IOException::class, InterruptedException::class)
    fun analyze(file: Path): AudioAnalysis {
        checkInterrupted()
        val path = file.toAbsolutePath()
        val before = Files.readAttributes(path, BasicFileAttributes::class.java)
        if (!before.isRegularFile) throw IOException("Not a regular audio file: $file")
        val stream = probe(path)
        val native = analyzeNative(path, stream)
        val waveform = analyzeWaveform(path, stream, native)
        val after = Files.readAttributes(path, BasicFileAttributes::class.java)
        if (before.size() != after.size() ||
            before.lastModifiedTime() != after.lastModifiedTime() ||
            before.fileKey() != after.fileKey()
        ) {
            throw IOException("Audio file changed during analysis: $file")
        }
        checkInterrupted()
        return AudioAnalysis(
            audioHash = native.hash,
            version = ANALYSIS_VERSION,
            features = native.features,
            opening = native.opening,
            closing = native.closing,
            durationSeconds = native.frames.toDouble() / stream.rate,
            waveformPeak = waveform.peaks,
            waveformLoudness = waveform.loudness,
        )
    }

    private fun probe(path: Path): Stream {
        val text = runAudioTool(
            listOf(
                "ffprobe", "-v", "error", "-protocol_whitelist", "file,pipe",
                "-select_streams", "a:0", "-show_entries", "stream=sample_rate,channels,channel_layout",
                "-of", "json", path.toString(),
            ),
        ) { input ->
            val bytes = input.readNBytes(BUFFER_BYTES + 1)
            if (bytes.size > BUFFER_BYTES) throw IOException("Audio stream metadata too large")
            bytes.toString(Charsets.UTF_8)
        }
        val info = try {
            val root = Json.parseToJsonElement(text) as? JsonObject
            (root?.get("streams") as? JsonArray)?.firstOrNull() as? JsonObject
        } catch (e: IllegalArgumentException) {
            throw IOException("Invalid audio metadata: $path", e)
        } ?: throw IOException("No audio stream: $path")
        val rate = (info["sample_rate"] as? JsonPrimitive)?.intOrNull ?: 0
        val channels = (info["channels"] as? JsonPrimitive)?.intOrNull ?: 0
        if (rate <= 0 || channels !in 1..BUFFER_BYTES / 4) {
            throw IOException("Invalid audio stream: $path")
        }
        val layout = (info["channel_layout"] as? JsonPrimitive)?.contentOrNull ?: when (channels) {
            1 -> "mono"
            2 -> "stereo"
            else -> "unspecified"
        }
        return Stream(rate, channels, layout)
    }

    private fun analyzeNative(path: Path, stream: Stream): NativeAnalysis {
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update("pcm-v1:${stream.rate}:${stream.channels}:${stream.layout}\n".toByteArray(Charsets.UTF_8))
        val sectionFrames = minOf(stream.rate.toLong() * SECTION_SECONDS, MAX_SECTION_FRAMES).toInt()
        val features = BandFeatures(stream.rate)
        val opening = BandFeatures(stream.rate)
        val tail = SampleRing(sectionFrames)
        runAudioTool(ffmpeg(path, "-c:a", "pcm_s32le", "-f", "s32le", "pipe:1")) { input ->
            val frameBytes = stream.channels * 4
            val block = ByteArray(minOf(4096, BUFFER_BYTES / frameBytes) * frameBytes)
            val samples = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
            while (true) {
                checkInterrupted()
                val size = input.readNBytes(block, 0, block.size)
                if (size == 0) break
                if (size % frameBytes != 0) throw IOException("Incomplete PCM frame")
                hash.update(block, 0, size)
                for (offset in 0 until size step frameBytes) {
                    val sample = samples.getInt(offset)
                    val value = sample / 2147483648.0
                    if (features.frames < sectionFrames) opening.add(value)
                    features.add(value)
                    tail.add(sample)
                }
            }
        }
        if (features.frames == 0L) throw IOException("Cannot decode $path")

        val whole = features.vector()
        val closing = if (features.frames <= sectionFrames) {
            whole
        } else {
            val end = BandFeatures(stream.rate)
            tail.forEach { sample -> end.add(sample / 2147483648.0) }
            end.vector()
        }
        // A resampler can emit zero samples for clips shorter than its filter.
        val fallback = if (features.frames.toDouble() / stream.rate < 0.02) {
            val waveform = WaveformBins(features.frames)
            tail.forEach { sample -> waveform.add(sample / 2147483648.0) }
            waveform.result()
        } else null
        return NativeAnalysis(
            "pcm-v1:${HexFormat.of().formatHex(hash.digest())}",
            whole,
            opening.vector(),
            closing,
            features.frames,
            fallback,
        )
    }

    private fun analyzeWaveform(path: Path, stream: Stream, native: NativeAnalysis): Waveform {
        val expectedSamples = maxOf(1L, Math.round(native.frames.toDouble() * WAVEFORM_RATE / stream.rate))
        val bins = WaveformBins(expectedSamples)
        runAudioTool(
            ffmpeg(
                path, "-ac", "1", "-ar", WAVEFORM_RATE.toString(),
                "-c:a", "pcm_s16le", "-f", "s16le", "pipe:1",
            ),
        ) { input ->
            val block = ByteArray(8192)
            val samples = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
            while (true) {
                checkInterrupted()
                val size = input.readNBytes(block, 0, block.size)
                if (size == 0) break
                if (size % 2 != 0) throw IOException("Incomplete waveform sample")
                for (offset in 0 until size step 2) {
                    bins.add(samples.getShort(offset) / 32768.0)
                }
            }
        }
        return if (bins.count > 0) bins.result()
        else native.shortWaveform ?: throw IOException("Cannot decode waveform: $path")
    }

    private data class Stream(val rate: Int, val channels: Int, val layout: String)

    private data class NativeAnalysis(
        val hash: String,
        val features: List<Double>,
        val opening: List<Double>,
        val closing: List<Double>,
        val frames: Long,
        val shortWaveform: Waveform?,
    )

    private class BandFeatures(rate: Int) {
        private val gains = doubleArrayOf(100.0, 400.0, 1600.0, 6400.0)
            .map { 1 - Math.exp(-2 * Math.PI * it / rate) }.toDoubleArray()
        private val filter = DoubleArray(4)
        private val energy = DoubleArray(5)
        var frames = 0L
            private set

        fun add(sample: Double) {
            var lower = 0.0
            for (band in filter.indices) {
                filter[band] += gains[band] * (sample - filter[band])
                val value = filter[band] - lower
                energy[band] += value * value
                lower = filter[band]
            }
            energy[4] += (sample - lower) * (sample - lower)
            frames++
        }

        fun vector(): List<Double> {
            // Match Java's compensated DoubleStream.sum used by pcm-v1.
            val total = Arrays.stream(energy).sum()
            val features = energy.map { Math.sqrt(it / maxOf(total, 1e-20)) }
            return features + Math.sqrt(total / frames)
        }
    }

    private class SampleRing(capacity: Int) {
        private val samples = IntArray(capacity)
        private var next = 0
        private var size = 0

        fun add(sample: Int) {
            samples[next] = sample
            next++
            if (next == samples.size) next = 0
            if (size < samples.size) size++
        }

        fun forEach(action: (Int) -> Unit) {
            var index = if (size == samples.size) next else 0
            repeat(size) { frame ->
                if (frame % 4096 == 0) checkInterrupted()
                action(samples[index])
                index++
                if (index == samples.size) index = 0
            }
        }
    }

    private data class Waveform(val peaks: List<Double>, val loudness: List<Double>)

    private class WaveformBins(private val expectedSamples: Long) {
        private val peaks = DoubleArray(96)
        private val energy = DoubleArray(512)
        private val counts = LongArray(512)
        var count = 0L
            private set

        fun add(sample: Double) {
            val peakBin = minOf(peaks.lastIndex.toLong(), count * peaks.size / expectedSamples).toInt()
            val detailBin = minOf(energy.lastIndex.toLong(), count * energy.size / expectedSamples).toInt()
            peaks[peakBin] = maxOf(peaks[peakBin], Math.abs(sample))
            energy[detailBin] += sample * sample
            counts[detailBin]++
            count++
        }

        fun result(): Waveform {
            val max = maxOf(1e-6, peaks.max())
            val meanSquare = energy.mapIndexed { bin, sum -> if (counts[bin] == 0L) 0.0 else sum / counts[bin] }
            val reference = maxOf(1e-12, meanSquare.max())
            return Waveform(
                peaks.map { it / max },
                meanSquare.map {
                    val level = maxOf(-35.0, 10 * Math.log10(it / reference))
                    Math.pow((level + 35) / 35, 2.4)
                },
            )
        }
    }

    private companion object {
        const val SECTION_SECONDS = 10L
        const val MAX_SECTION_FRAMES = 8_000_000L
        const val BUFFER_BYTES = 64 * 1024
        const val WAVEFORM_RATE = 8000

        fun ffmpeg(path: Path, vararg output: String): List<String> = listOf(
            "ffmpeg", "-nostdin", "-v", "error", "-xerror", "-protocol_whitelist",
            "file,pipe", "-threads", "1", "-filter_threads", "1",
            "-i", path.toString(), "-map", "0:a:0", "-map_metadata", "-1", "-threads", "1",
        ) + output

        fun checkInterrupted() {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Audio analysis interrupted")
        }

        // Pipe reads themselves are blocking and not interruptible. Read on a
        // worker so the calling thread can interrupt the wait, then terminate
        // and reap the tool even when it was blocked producing output.
        fun <T> runAudioTool(args: List<String>, read: (InputStream) -> T): T {
            checkInterrupted()
            val process = ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.INHERIT).start()
            val task = FutureTask {
                val result = process.inputStream.use(read)
                if (process.waitFor() != 0) throw IOException("${args.first()} exited unsuccessfully")
                result
            }
            val worker = Thread(task, "sonic-${args.first()}").apply { isDaemon = true }
            try {
                process.outputStream.close()
                worker.start()
                return task.get()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            } finally {
                if (process.isAlive) process.destroyForcibly()
                task.cancel(true)
                // Do not leave either the child or its reader behind on cancellation.
                var interrupted = Thread.interrupted()
                while (process.isAlive || worker.isAlive) {
                    try {
                        process.waitFor()
                        worker.join()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                try {
                    process.inputStream.close()
                } finally {
                    if (interrupted) Thread.currentThread().interrupt()
                }
            }
        }
    }
}
