package com.sidpatchy.sparrow.sonic.standalone

import com.sidpatchy.sparrow.sonic.AudioAnalyzer
import com.sidpatchy.sparrow.sonic.CatalogTrack
import com.sidpatchy.sparrow.sonic.SonicConnector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.coroutines.coroutineContext

data class IndexReport(val status: IndexStatus, val attempted: Int, val succeeded: Int)

/**
 * Reconciles a complete catalog before analyzing its missing audio. The default is deliberately
 * sequential: one transfer, one decoder and one track's worth of scratch disk at a time.
 */
class Indexer(
    private val store: SqliteStore,
    private val analyzer: AudioAnalyzer = AudioAnalyzer(),
    private val scratchDirectory: Path? = null,
) {
    suspend fun index(
        connector: SonicConnector,
        refresh: Boolean = false,
        limit: Int = Int.MAX_VALUE,
        onTrack: (CatalogTrack, Boolean) -> Unit = { _, _ -> },
    ): IndexReport = withContext(Dispatchers.IO) {
        require(limit >= 0)
        val source = connector.sourceId
        require(source.isNotBlank())
        store.beginInventory(source)
        val generation = try {
            connector.tracks().collect { track ->
                coroutineContext.ensureActive()
                store.stageTrack(source, track)
            }
            // Offset-based inventories can silently skip an active ID when paging over a
            // changing catalog. Require independent confirmation of every inferred removal.
            val missing = store.missingTrackIds(source)
            if (missing.isNotEmpty()) {
                val stillMissing = store.activeTrackIds(source).toMutableSet()
                val seen = HashSet<String>()
                connector.tracks().collect { track ->
                    coroutineContext.ensureActive()
                    check(seen.add(track.id)) { "Duplicate track ID during inventory verification" }
                    stillMissing.remove(track.id)
                }
                check(stillMissing == missing) { "Inventory changed during removal verification; retry the scan" }
            }
            coroutineContext.ensureActive()
            store.finishInventory(source, refresh)
        } catch (failure: Throwable) {
            runCatching { store.abortInventory(source) }.onFailure(failure::addSuppressed)
            throw failure
        }

        if (limit == 0) return@withContext IndexReport(store.status(source), 0, 0)
        var attempted = 0
        var succeeded = 0
        val scratchLock = Any()
        var activeFile: Path? = null
        var shuttingDown = false
        val shutdownHook = Thread({
            synchronized(scratchLock) {
                shuttingDown = true
                activeFile?.let { runCatching { Files.deleteIfExists(it) } }
            }
        }, "sonic-index-scratch-cleanup")
        val runtime = Runtime.getRuntime()
        runtime.addShutdownHook(shutdownHook)
        try {
            while (attempted < limit) {
                coroutineContext.ensureActive()
                val page = store.pendingPage(source, generation, minOf(64, limit - attempted))
                if (page.isEmpty()) break
                for (track in page) {
                    coroutineContext.ensureActive()
                    if (!store.claimTrack(source, track, generation)) continue
                    attempted++
                    val file = synchronized(scratchLock) {
                        check(!shuttingDown) { "Indexing interrupted by shutdown" }
                        val created =
                            if (scratchDirectory == null) Files.createTempFile("sparrow-sonic-", ".audio")
                            else Files.createTempFile(scratchDirectory, "sparrow-sonic-", ".audio")
                        activeFile = created
                        created
                    }
                    val success = try {
                        val kind = Files.newOutputStream(
                            file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING,
                        ).buffered().use { output ->
                            connector.copyAudio(track) { bytes ->
                                coroutineContext.ensureActive()
                                output.write(bytes)
                            }
                        }
                        val analysis = runInterruptible { analyzer.analyze(file) }
                        coroutineContext.ensureActive()
                        store.saveAnalysis(source, track, analysis, kind, generation).also { saved ->
                            if (saved) succeeded++
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        // A remote transport exception can include its authenticated audio URL.
                        val message = if (failure is OpenSubsonicConnector.ConnectorFailure) {
                            failure.message ?: "OpenSubsonic request failed"
                        } else {
                            failure.javaClass.simpleName
                        }
                        store.recordFailure(source, track, message, generation)
                        false
                    } finally {
                        synchronized(scratchLock) {
                            Files.deleteIfExists(file)
                            activeFile = null
                        }
                    }
                    onTrack(track, success)
                }
            }
        } finally {
            runCatching { runtime.removeShutdownHook(shutdownHook) }
        }
        IndexReport(store.status(source), attempted, succeeded)
    }
}
