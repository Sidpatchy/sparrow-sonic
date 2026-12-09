package com.sidpatchy.sparrow.sonic.standalone

import com.sidpatchy.sparrow.sonic.ANALYSIS_VERSION
import com.sidpatchy.sparrow.sonic.AnalyzedTrack
import com.sidpatchy.sparrow.sonic.AudioAnalysis
import com.sidpatchy.sparrow.sonic.AudioKind
import com.sidpatchy.sparrow.sonic.CatalogTrack
import com.sidpatchy.sparrow.sonic.RadioState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import org.sqlite.SQLiteConfig
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager

/**
 * Counts over the active source inventory. Failed tracks are retryable, so [failed] is a
 * subset of [pending]. A failed refresh can also count as [analyzed] if a compatible
 * earlier result is still available.
 */
data class IndexStatus(val total: Int, val analyzed: Int, val failed: Int, val pending: Int)

data class IndexFailure(val trackId: String, val message: String)

data class StoredRadioState(val state: RadioState, val revision: Long)

/**
 * Local catalog and analysis cache. Inventory pages are staged privately to this connection;
 * only a successful finish publishes changes or marks missing tracks unavailable. Beginning a
 * newer inventory of the same source supersedes an older inventory, even in another process.
 *
 * Track IDs are scoped to a source. Acoustic measurements are shared by decoded audio hash and
 * analysis version, while the kind of audio analyzed is specific to each track's association.
 * Neither removals, metadata changes nor reanalysis delete historical acoustic measurements.
 */
class SqliteStore(path: Path) : AutoCloseable {
    private val connection = run {
        val database = path.toAbsolutePath()
        Files.createDirectories(database.parent)
        val config = SQLiteConfig().apply { setBusyTimeout(5000) }
        DriverManager.getConnection("jdbc:sqlite:$database", config.toProperties())
    }
    private val inventories = mutableMapOf<String, Long>()

    init {
        try {
            transaction { initializeSchema() }
        } catch (failure: Throwable) {
            runCatching { connection.close() }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    private fun initializeSchema() {
        connection.createStatement().use { statement ->
            statement.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS sonic_sources (
                    source_id TEXT PRIMARY KEY NOT NULL,
                    inventory_generation INTEGER NOT NULL
                )
                """.trimIndent()
            )
            statement.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS sonic_catalog (
                    source_id TEXT NOT NULL,
                    track_id TEXT NOT NULL,
                    metadata TEXT NOT NULL,
                    fingerprint TEXT NOT NULL,
                    active INTEGER NOT NULL,
                    audio_hash TEXT,
                    audio_kind TEXT,
                    error TEXT,
                    refresh_pending INTEGER NOT NULL DEFAULT 0,
                    last_attempt_generation INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (source_id, track_id)
                )
                """.trimIndent()
            )
            statement.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS sonic_radio_stations (
                    source_id TEXT NOT NULL,
                    station_id TEXT NOT NULL,
                    state TEXT NOT NULL,
                    revision INTEGER NOT NULL DEFAULT 1,
                    PRIMARY KEY (source_id, station_id)
                )
                """.trimIndent()
            )
            statement.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS sonic_analyses (
                    audio_hash TEXT NOT NULL,
                    version INTEGER NOT NULL,
                    analysis TEXT NOT NULL,
                    waveform_peak TEXT NOT NULL,
                    waveform_loudness TEXT NOT NULL,
                    PRIMARY KEY (audio_hash, version)
                )
                """.trimIndent()
            )
            statement.executeUpdate(
                """
                CREATE TEMP TABLE sonic_staged_tracks (
                    source_id TEXT NOT NULL,
                    track_id TEXT NOT NULL,
                    metadata TEXT NOT NULL,
                    fingerprint TEXT NOT NULL,
                    PRIMARY KEY (source_id, track_id)
                )
                """.trimIndent()
            )
        }
        ensureColumn("sonic_catalog", "refresh_pending", "INTEGER NOT NULL DEFAULT 0")
        ensureColumn("sonic_catalog", "last_attempt_generation", "INTEGER NOT NULL DEFAULT 0")
        ensureColumn("sonic_radio_stations", "revision", "INTEGER NOT NULL DEFAULT 1")
        connection.createStatement().use {
            it.executeUpdate(
                """
                CREATE INDEX IF NOT EXISTS sonic_pending_order ON sonic_catalog
                    (source_id, active, (error IS NOT NULL), last_attempt_generation, track_id)
                """.trimIndent()
            )
        }
    }

    @Synchronized
    fun beginInventory(sourceId: String) {
        check(sourceId !in inventories) { "Inventory already started for $sourceId" }
        inventories[sourceId] = transaction {
            connection.prepareStatement(
                """
                INSERT INTO sonic_sources (source_id, inventory_generation) VALUES (?, 1)
                ON CONFLICT (source_id) DO UPDATE SET inventory_generation = inventory_generation + 1
                """.trimIndent()
            ).use {
                it.setString(1, sourceId)
                it.executeUpdate()
            }
            generation(sourceId)
        }
    }

    @Synchronized
    fun stageTrack(sourceId: String, track: CatalogTrack) {
        check(sourceId in inventories) { "No inventory started for $sourceId" }
        connection.prepareStatement(
            """
            INSERT INTO sonic_staged_tracks (source_id, track_id, metadata, fingerprint)
            VALUES (?, ?, ?, ?)
            """.trimIndent()
        ).use {
            it.setString(1, sourceId)
            it.setString(2, track.id)
            it.setString(3, Json.encodeToString(track))
            it.setString(4, fingerprint(track))
            it.executeUpdate()
        }
    }

    @Synchronized
    fun finishInventory(sourceId: String, refresh: Boolean = false): Long {
        val startedGeneration = checkNotNull(inventories[sourceId]) { "No inventory started for $sourceId" }
        transaction {
            check(generation(sourceId) == startedGeneration) { "Inventory superseded for $sourceId" }
            connection.prepareStatement(
                """
                INSERT INTO sonic_catalog (source_id, track_id, metadata, fingerprint, active)
                SELECT source_id, track_id, metadata, fingerprint, 1
                FROM sonic_staged_tracks WHERE source_id = ?
                ON CONFLICT (source_id, track_id) DO UPDATE SET
                    metadata = excluded.metadata,
                    fingerprint = excluded.fingerprint,
                    active = 1,
                    audio_hash = CASE WHEN sonic_catalog.active = 1 AND sonic_catalog.fingerprint = excluded.fingerprint
                                      THEN sonic_catalog.audio_hash END,
                    audio_kind = CASE WHEN sonic_catalog.active = 1 AND sonic_catalog.fingerprint = excluded.fingerprint
                                      THEN sonic_catalog.audio_kind END,
                    error = CASE WHEN sonic_catalog.active = 1 AND sonic_catalog.fingerprint = excluded.fingerprint
                                 THEN sonic_catalog.error END,
                    refresh_pending = CASE WHEN sonic_catalog.active = 1 THEN sonic_catalog.refresh_pending ELSE 0 END,
                    last_attempt_generation = CASE
                        WHEN sonic_catalog.active = 1 AND sonic_catalog.fingerprint = excluded.fingerprint
                        THEN sonic_catalog.last_attempt_generation ELSE 0 END
                """.trimIndent()
            ).use {
                it.setString(1, sourceId)
                it.executeUpdate()
            }
            connection.prepareStatement(
                """
                UPDATE sonic_catalog SET active = 0 WHERE source_id = ? AND active = 1
                AND NOT EXISTS (
                    SELECT 1 FROM sonic_staged_tracks s
                    WHERE s.source_id = sonic_catalog.source_id AND s.track_id = sonic_catalog.track_id
                )
                """.trimIndent()
            ).use {
                it.setString(1, sourceId)
                it.executeUpdate()
            }
            if (refresh) markRefresh(sourceId)
            clearStaging(sourceId)
        }
        inventories.remove(sourceId)
        return startedGeneration
    }

    /** Active IDs that would be removed if the currently staged snapshot were published. */
    @Synchronized
    fun missingTrackIds(sourceId: String): Set<String> {
        check(sourceId in inventories) { "No inventory started for $sourceId" }
        return trackIds(
            sourceId,
            """
            AND NOT EXISTS (
                SELECT 1 FROM sonic_staged_tracks s
                WHERE s.source_id = c.source_id AND s.track_id = c.track_id
            )
            """.trimIndent()
        )
    }

    @Synchronized
    fun activeTrackIds(sourceId: String): Set<String> = trackIds(sourceId, "")

    @Synchronized
    fun abortInventory(sourceId: String) {
        if (sourceId in inventories) {
            clearStaging(sourceId)
            inventories.remove(sourceId)
        }
    }

    /** Missing current-version results and failed attempts are retried; refresh selects every active track. */
    @Synchronized
    fun pending(sourceId: String, refresh: Boolean = false): List<CatalogTrack> =
        connection.prepareStatement(
            """
            SELECT c.metadata $activeAnalyses
            AND (? OR a.audio_hash IS NULL OR c.error IS NOT NULL OR c.refresh_pending = 1)
            ORDER BY c.track_id
            """.trimIndent()
        ).use {
            it.setInt(1, ANALYSIS_VERSION)
            it.setString(2, sourceId)
            it.setBoolean(3, refresh)
            it.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(Json.decodeFromString<CatalogTrack>(rows.getString(1)))
                }
            }
        }

    /**
     * Bounded work for one completed inventory. Healthy outstanding jobs precede failures;
     * within each group the oldest attempt wins, preventing small limits from starving later jobs.
     */
    @Synchronized
    fun pendingPage(sourceId: String, generation: Long, limit: Int): List<CatalogTrack> {
        require(limit >= 0)
        if (limit == 0) return emptyList()
        return connection.prepareStatement(
            """
            SELECT c.metadata $activeAnalyses
            AND (a.audio_hash IS NULL OR c.error IS NOT NULL OR c.refresh_pending = 1)
            AND c.last_attempt_generation < ?
            AND EXISTS (SELECT 1 FROM sonic_sources s
                WHERE s.source_id = c.source_id AND s.inventory_generation = ?)
            ORDER BY c.error IS NOT NULL, c.last_attempt_generation, c.track_id
            LIMIT ?
            """.trimIndent()
        ).use {
            it.setInt(1, ANALYSIS_VERSION)
            it.setString(2, sourceId)
            it.setLong(3, generation)
            it.setLong(4, generation)
            it.setInt(5, limit)
            it.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(Json.decodeFromString<CatalogTrack>(rows.getString(1)))
                }
            }
        }
    }

    /** Mark a single attempt immediately before work, excluding it from further claims in this run. */
    @Synchronized
    fun claimTrack(sourceId: String, track: CatalogTrack, generation: Long): Boolean =
        connection.prepareStatement(
            """
            UPDATE sonic_catalog SET last_attempt_generation = ?
            WHERE source_id = ? AND track_id = ? AND active = 1 AND fingerprint = ?
            AND last_attempt_generation < ?
            AND EXISTS (SELECT 1 FROM sonic_sources s
                WHERE s.source_id = sonic_catalog.source_id AND s.inventory_generation = ?)
            AND (error IS NOT NULL OR refresh_pending = 1 OR NOT EXISTS (
                SELECT 1 FROM sonic_analyses a
                WHERE a.audio_hash = sonic_catalog.audio_hash AND a.version = ?
            ))
            """.trimIndent()
        ).use {
            it.setLong(1, generation)
            it.setString(2, sourceId)
            it.setString(3, track.id)
            it.setString(4, fingerprint(track))
            it.setLong(5, generation)
            it.setLong(6, generation)
            it.setInt(7, ANALYSIS_VERSION)
            it.executeUpdate() != 0
        }

    /**
     * Mark refresh work for an already published catalog. Active workers are superseded;
     * prefer [finishInventory] with refresh for an index run.
     */
    @Synchronized
    fun requestRefresh(sourceId: String) {
        transaction {
            connection.prepareStatement(
                "UPDATE sonic_sources SET inventory_generation = inventory_generation + 1 WHERE source_id = ?"
            ).use {
                it.setString(1, sourceId)
                it.executeUpdate()
            }
            markRefresh(sourceId)
        }
    }

    private fun markRefresh(sourceId: String) {
        connection.prepareStatement(
            "UPDATE sonic_catalog SET refresh_pending = 1 WHERE source_id = ? AND active = 1"
        ).use {
            it.setString(1, sourceId)
            it.executeUpdate()
        }
    }

    /**
     * Publish only if the track is still available with the candidate audio identity supplied
     * to the worker. Index workers supply their inventory generation so a newer run can
     * supersede them even when the fingerprint has not changed. A null generation is
     * available to direct callers that manage concurrency themselves.
     * Replacements invisible to the fingerprint cannot be distinguished from the previously
     * inventoried track until a fresh decode.
     */
    @Synchronized
    fun saveAnalysis(
        sourceId: String,
        track: CatalogTrack,
        analysis: AudioAnalysis,
        kind: AudioKind,
        generation: Long? = null,
    ): Boolean =
        transaction {
            val updated = connection.prepareStatement(
                """
                UPDATE sonic_catalog SET audio_hash = ?, audio_kind = ?, error = NULL, refresh_pending = 0
                WHERE source_id = ? AND track_id = ? AND active = 1 AND fingerprint = ?
                $currentGeneration
                """.trimIndent()
            ).use {
                it.setString(1, analysis.audioHash)
                it.setString(2, kind.name)
                it.setString(3, sourceId)
                it.setString(4, track.id)
                it.setString(5, fingerprint(track))
                it.setObject(6, generation)
                it.setObject(7, generation)
                it.executeUpdate()
            }
            if (updated != 0) {
                connection.prepareStatement(
                    """
                    INSERT INTO sonic_analyses (audio_hash, version, analysis, waveform_peak, waveform_loudness)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (audio_hash, version) DO UPDATE SET
                        analysis = excluded.analysis,
                        waveform_peak = excluded.waveform_peak,
                        waveform_loudness = excluded.waveform_loudness
                    """.trimIndent()
                ).use {
                    it.setString(1, analysis.audioHash)
                    it.setInt(2, analysis.version)
                    it.setString(3, Json.encodeToString(analysis.copy(waveformPeak = emptyList(), waveformLoudness = emptyList())))
                    it.setString(4, Json.encodeToString(analysis.waveformPeak))
                    it.setString(5, Json.encodeToString(analysis.waveformLoudness))
                    it.executeUpdate()
                }
            }
            updated != 0
        }

    /** A failed refresh keeps the last available result for the same candidate audio identity. */
    @Synchronized
    fun recordFailure(sourceId: String, track: CatalogTrack, message: String, generation: Long? = null): Boolean =
        connection.prepareStatement(
            """
            UPDATE sonic_catalog SET error = ?
            WHERE source_id = ? AND track_id = ? AND active = 1 AND fingerprint = ?
            $currentGeneration
            """.trimIndent()
        ).use {
            it.setString(1, message)
            it.setString(2, sourceId)
            it.setString(3, track.id)
            it.setString(4, fingerprint(track))
            it.setObject(5, generation)
            it.setObject(6, generation)
            it.executeUpdate() != 0
        }

    /**
     * Only compatible analysis is exposed to recommendation callers. Waveforms are left empty
     * in this catalog-wide projection; load an individual complete result with [fullAnalysis].
     */
    @Synchronized
    fun tracks(sourceId: String): List<AnalyzedTrack> =
        connection.prepareStatement(
            "SELECT c.metadata, a.analysis, c.audio_kind $activeAnalyses ORDER BY c.track_id"
        ).use {
            it.setInt(1, ANALYSIS_VERSION)
            it.setString(2, sourceId)
            it.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        val track = Json.decodeFromString<CatalogTrack>(rows.getString(1))
                        val analysis = rows.getString(2)?.let { Json.decodeFromString<AudioAnalysis>(it) }
                        val kind = if (analysis != null) AudioKind.valueOf(rows.getString(3)) else null
                        add(AnalyzedTrack(track, analysis, kind))
                    }
                }
            }
        }

    /** Returns the complete current-version analysis, including both display waveforms. */
    @Synchronized
    fun fullAnalysis(sourceId: String, trackId: String): AudioAnalysis? =
        connection.prepareStatement(
            "SELECT a.analysis, a.waveform_peak, a.waveform_loudness $activeAnalyses AND c.track_id = ?"
        ).use {
            it.setInt(1, ANALYSIS_VERSION)
            it.setString(2, sourceId)
            it.setString(3, trackId)
            it.executeQuery().use { rows ->
                if (!rows.next()) return null
                val data = rows.getString(1) ?: return null
                Json.decodeFromString<AudioAnalysis>(data).copy(
                    waveformPeak = Json.decodeFromString(rows.getString(2)),
                    waveformLoudness = Json.decodeFromString(rows.getString(3)),
                )
            }
        }

    /** Latest failed attempt for each active track; callers should supply sanitized messages. */
    @Synchronized
    fun failures(sourceId: String): List<IndexFailure> =
        connection.prepareStatement(
            """
            SELECT track_id, error FROM sonic_catalog
            WHERE source_id = ? AND active = 1 AND error IS NOT NULL
            ORDER BY track_id
            """.trimIndent()
        ).use {
            it.setString(1, sourceId)
            it.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(IndexFailure(rows.getString(1), rows.getString(2)))
                }
            }
        }

    @Synchronized
    fun status(sourceId: String): IndexStatus =
        connection.prepareStatement(
            """
            SELECT COUNT(*), COUNT(a.audio_hash), COUNT(c.error),
                COUNT(CASE WHEN a.audio_hash IS NULL OR c.error IS NOT NULL OR c.refresh_pending = 1 THEN 1 END)
            $activeAnalyses
            """.trimIndent()
        ).use {
            it.setInt(1, ANALYSIS_VERSION)
            it.setString(2, sourceId)
            it.executeQuery().use { rows ->
                check(rows.next())
                IndexStatus(rows.getInt(1), rows.getInt(2), rows.getInt(3), rows.getInt(4))
            }
        }

    @Synchronized
    fun radioState(sourceId: String, stationId: String): RadioState? =
        versionedRadioState(sourceId, stationId)?.state

    @Synchronized
    fun versionedRadioState(sourceId: String, stationId: String): StoredRadioState? =
        connection.prepareStatement(
            "SELECT state, revision FROM sonic_radio_stations WHERE source_id = ? AND station_id = ?"
        ).use {
            it.setString(1, sourceId)
            it.setString(2, stationId)
            it.executeQuery().use { rows ->
                if (rows.next()) StoredRadioState(Json.decodeFromString(rows.getString(1)), rows.getLong(2)) else null
            }
        }

    @Synchronized
    fun saveRadioState(sourceId: String, stationId: String, state: RadioState) {
        connection.prepareStatement(
            """
            INSERT INTO sonic_radio_stations (source_id, station_id, state, revision) VALUES (?, ?, ?, 1)
            ON CONFLICT (source_id, station_id) DO UPDATE SET
                state = excluded.state, revision = sonic_radio_stations.revision + 1
            """.trimIndent()
        ).use {
            it.setString(1, sourceId)
            it.setString(2, stationId)
            it.setString(3, Json.encodeToString(state))
            it.executeUpdate()
        }
    }

    /** A null revision expects a new station; existing stations require their exact revision. */
    @Synchronized
    fun saveRadioStateIfCurrent(
        sourceId: String,
        stationId: String,
        expectedRevision: Long?,
        state: RadioState,
    ): Boolean {
        val data = Json.encodeToString(state)
        if (expectedRevision == null) {
            return connection.prepareStatement(
                """
                INSERT INTO sonic_radio_stations (source_id, station_id, state, revision) VALUES (?, ?, ?, 1)
                ON CONFLICT (source_id, station_id) DO NOTHING
                """.trimIndent()
            ).use {
                it.setString(1, sourceId)
                it.setString(2, stationId)
                it.setString(3, data)
                it.executeUpdate() != 0
            }
        }
        return connection.prepareStatement(
            """
            UPDATE sonic_radio_stations SET state = ?, revision = revision + 1
            WHERE source_id = ? AND station_id = ? AND revision = ?
            """.trimIndent()
        ).use {
            it.setString(1, data)
            it.setString(2, sourceId)
            it.setString(3, stationId)
            it.setLong(4, expectedRevision)
            it.executeUpdate() != 0
        }
    }

    @Synchronized
    override fun close() {
        connection.close()
        inventories.clear()
    }

    private fun generation(sourceId: String): Long =
        connection.prepareStatement("SELECT inventory_generation FROM sonic_sources WHERE source_id = ?").use {
            it.setString(1, sourceId)
            it.executeQuery().use { rows ->
                check(rows.next())
                rows.getLong(1)
            }
        }

    private fun clearStaging(sourceId: String) {
        connection.prepareStatement("DELETE FROM sonic_staged_tracks WHERE source_id = ?").use {
            it.setString(1, sourceId)
            it.executeUpdate()
        }
    }

    private fun trackIds(sourceId: String, condition: String): Set<String> =
        connection.prepareStatement(
            "SELECT c.track_id FROM sonic_catalog c WHERE c.source_id = ? AND c.active = 1 $condition"
        ).use {
            it.setString(1, sourceId)
            it.executeQuery().use { rows ->
                buildSet {
                    while (rows.next()) add(rows.getString(1))
                }
            }
        }

    /** Upgrade databases created before the scheduling and station revision fields existed. */
    private fun ensureColumn(table: String, column: String, definition: String) {
        val exists = connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info($table)").use { rows ->
                var found = false
                while (rows.next()) {
                    if (rows.getString("name") == column) found = true
                }
                found
            }
        }
        if (!exists) connection.createStatement().use {
            it.executeUpdate("ALTER TABLE $table ADD COLUMN $column $definition")
        }
    }

    private fun <T> transaction(block: () -> T): T {
        // Reserve the writer before checking inventory generations. Explicit SQLite transaction
        // commands avoid JDBC commit() opening a second transaction immediately after the commit.
        connection.createStatement().use { it.execute("BEGIN IMMEDIATE") }
        try {
            val result = block()
            connection.createStatement().use { it.execute("COMMIT") }
            return result
        } catch (failure: Throwable) {
            runCatching { connection.createStatement().use { it.execute("ROLLBACK") } }
                .onFailure(failure::addSuppressed)
            throw failure
        }
    }

    private companion object {
        private val currentGeneration = """
            AND (? IS NULL OR EXISTS (SELECT 1 FROM sonic_sources s
                WHERE s.source_id = sonic_catalog.source_id AND s.inventory_generation = ?))
        """.trimIndent()

        private val activeAnalyses = """
            FROM sonic_catalog c
            LEFT JOIN sonic_analyses a ON a.audio_hash = c.audio_hash AND a.version = ?
            WHERE c.source_id = ? AND c.active = 1
        """.trimIndent()

        /**
         * Generic revisions, size, duration and stable catalog metadata are a conservative
         * heuristic, never a verified audio hash. A connector may only have a creation date
         * for its revision. Retagging may therefore cause a fresh decode, but listener-specific
         * metadata has no bearing on acoustic measurements.
         * Explicit refresh must be used to detect replacements invisible to these fields.
         */
        private fun fingerprint(track: CatalogTrack): String = buildJsonArray {
            add(track.revision)
            add(track.size)
            add(track.durationSeconds)
            add(track.title)
            add(track.artist)
            add(track.album)
            add(track.albumId)
            add(track.artistId)
            add(track.disc)
            add(track.position)
        }.toString()
    }
}
