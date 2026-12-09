package com.sidpatchy.sparrow.sonic.standalone

import com.sidpatchy.sparrow.sonic.AudioKind
import com.sidpatchy.sparrow.sonic.CatalogTrack
import com.sidpatchy.sparrow.sonic.Recommendations
import com.sidpatchy.sparrow.sonic.SonicConnector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IndexerTest {
    @Test
    fun resumesAnalysisAndSuppliesRadioFromPersistedTracks() = runBlocking {
        val directory = Files.createTempDirectory("sonic-index-test")
        try {
            val tracks = listOf(
                CatalogTrack("a", "First", artist = "One", starred = true, revision = "1"),
                CatalogTrack("b", "Second", artist = "Two", revision = "1"),
                CatalogTrack("c", "Third", artist = "Three", revision = "1"),
            )
            val frequencies = mapOf("a" to 220.0, "b" to 240.0, "c" to 3000.0)
            val transfers = mutableListOf<String>()
            val connector = object : SonicConnector {
                override val sourceId = "test"
                override fun tracks() = flow { tracks.forEach { emit(it) } }
                override suspend fun copyAudio(track: CatalogTrack, write: suspend (ByteArray) -> Unit): AudioKind {
                    transfers.add(track.id)
                    val bytes = tone(frequencies.getValue(track.id))
                    for (offset in bytes.indices step 4096) {
                        write(bytes.copyOfRange(offset, minOf(offset + 4096, bytes.size)))
                    }
                    return AudioKind.ORIGINAL
                }
            }
            val database = directory.resolve("index.sqlite")
            SqliteStore(database).use { store ->
                val report = Indexer(store, scratchDirectory = directory).index(connector, limit = 1)
                assertEquals(3, report.status.total)
                assertEquals(1, report.succeeded)
                assertEquals(1, report.status.analyzed)
            }
            SqliteStore(database).use { store ->
                val report = Indexer(store, scratchDirectory = directory).index(connector)
                assertEquals(2, report.succeeded)
                assertEquals(3, report.status.analyzed)
                assertEquals(3, transfers.size)
                assertEquals(3, transfers.toSet().size)
                val stored = store.tracks(connector.sourceId)
                assertTrue(stored.all { it.analysis != null })
                assertEquals("b", Recommendations.similar(stored, "a", 1).single().track.id)
                val radio = Recommendations.radio(stored, seedId = "a", count = 2)
                assertEquals(setOf("b", "c"), radio.map { it.track.id }.toSet())
                assertEquals(0, Indexer(store, scratchDirectory = directory).index(connector).attempted)
            }
            Files.list(directory).use { files ->
                assertTrue(files.noneMatch { it.fileName.toString().endsWith(".audio") })
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun limitedRunsAdvancePastFailuresAndResumePersistedRefresh() = runBlocking {
        val directory = Files.createTempDirectory("sonic-limit-test")
        try {
            val catalog = listOf(CatalogTrack("a", "Broken"), CatalogTrack("b", "Healthy"), CatalogTrack("c", "Healthy"))
            val transfers = mutableListOf<String>()
            val connector = object : SonicConnector {
                override val sourceId = "test"
                override fun tracks() = flow { catalog.forEach { emit(it) } }
                override suspend fun copyAudio(track: CatalogTrack, write: suspend (ByteArray) -> Unit): AudioKind {
                    transfers.add(track.id)
                    if (track.id == "a") error("broken")
                    write(tone(if (track.id == "b") 220.0 else 240.0))
                    return AudioKind.ORIGINAL
                }
            }
            val database = directory.resolve("index.sqlite")
            SqliteStore(database).use { store ->
                val indexer = Indexer(store, scratchDirectory = directory)
                repeat(3) { assertEquals(1, indexer.index(connector, limit = 1).attempted) }
                assertEquals(listOf("a", "b", "c"), transfers)
                assertEquals(1, indexer.index(connector).attempted)
                assertEquals(listOf("a", "b", "c", "a"), transfers)
                val scheduled = indexer.index(connector, refresh = true, limit = 0)
                assertEquals(0, scheduled.attempted)
                assertEquals(3, scheduled.status.pending)
            }
            SqliteStore(database).use { store ->
                assertEquals(1, Indexer(store, scratchDirectory = directory).index(connector, limit = 1).succeeded)
                assertEquals("b", transfers.last())
                assertEquals(2, store.status(connector.sourceId).pending)
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun missingTracksRequireAgreementBetweenCompleteInventories() = runBlocking {
        val directory = Files.createTempDirectory("sonic-inventory-test")
        try {
            val first = CatalogTrack("a", "One")
            val second = CatalogTrack("b", "Two")
            var scans = 0
            var inventories = listOf(listOf(first, second))
            val connector = object : SonicConnector {
                override val sourceId = "test"
                override fun tracks() = flow {
                    inventories[scans++].forEach { emit(it) }
                }
                override suspend fun copyAudio(track: CatalogTrack, write: suspend (ByteArray) -> Unit): AudioKind =
                    error("limit zero should not transfer")
            }
            SqliteStore(directory.resolve("index.sqlite")).use { store ->
                val indexer = Indexer(store, scratchDirectory = directory)
                indexer.index(connector, limit = 0)
                assertEquals(1, scans)
                inventories = listOf(listOf(first), listOf(first, second))
                scans = 0
                assertFailsWith<IllegalStateException> { indexer.index(connector, limit = 0) }
                assertEquals(2, scans)
                assertEquals(listOf(first, second), store.pending(connector.sourceId))
                inventories = listOf(listOf(first), listOf(first))
                scans = 0
                indexer.index(connector, limit = 0)
                assertEquals(2, scans)
                assertEquals(listOf(first), store.pending(connector.sourceId))
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun cancelledTransferRemovesScratchAndCanBeRetried() = runBlocking {
        val directory = Files.createTempDirectory("sonic-cancel-test")
        try {
            var cancel = true
            val connector = object : SonicConnector {
                override val sourceId = "test"
                override fun tracks() = flow { emit(CatalogTrack("a", "One")) }
                override suspend fun copyAudio(track: CatalogTrack, write: suspend (ByteArray) -> Unit): AudioKind {
                    write(tone(220.0))
                    if (cancel) throw CancellationException("cancelled transfer")
                    return AudioKind.ORIGINAL
                }
            }
            SqliteStore(directory.resolve("index.sqlite")).use { store ->
                val indexer = Indexer(store, scratchDirectory = directory)
                assertFailsWith<CancellationException> { indexer.index(connector) }
                assertEquals(IndexStatus(1, 0, 0, 1), store.status(connector.sourceId))
                Files.list(directory).use { files ->
                    assertTrue(files.noneMatch { it.fileName.toString().endsWith(".audio") })
                }
                cancel = false
                assertEquals(1, indexer.index(connector).succeeded)
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun tone(frequency: Double): ByteArray {
        val sampleRate = 8000
        val dataSize = sampleRate * 2
        return ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + dataSize)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray())
            putInt(dataSize)
            repeat(sampleRate) { frame ->
                putShort((sin(2 * PI * frequency * frame / sampleRate) * 16_000).toInt().toShort())
            }
        }.array()
    }
}
