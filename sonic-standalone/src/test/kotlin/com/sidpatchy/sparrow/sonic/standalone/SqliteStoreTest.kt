package com.sidpatchy.sparrow.sonic.standalone

import com.sidpatchy.sparrow.sonic.ANALYSIS_VERSION
import com.sidpatchy.sparrow.sonic.AnalyzedTrack
import com.sidpatchy.sparrow.sonic.AudioAnalysis
import com.sidpatchy.sparrow.sonic.AudioKind
import com.sidpatchy.sparrow.sonic.CatalogTrack
import com.sidpatchy.sparrow.sonic.PlayedTrack
import com.sidpatchy.sparrow.sonic.RadioState
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqliteStoreTest {
    private val first = CatalogTrack("1", "One", size = 100, revision = "r1")
    private val second = CatalogTrack("2", "Two", size = 200)
    private val original = AudioKind.ORIGINAL

    @Test
    fun onlyCompletedInventoriesChangeAvailabilityAndSurviveRestart() = withDatabase { database ->
        SqliteStore(database).use { store ->
            inventory(store, "a", first, second)
            inventory(store, "b", first)
            store.saveAnalysis("a", first, analysis("one"), original)
            store.beginInventory("a")
            store.stageTrack("a", first.copy(revision = "r2"))
            assertEquals(listOf(first, second), store.tracks("a").map { it.track })
            store.abortInventory("a")
            assertEquals(IndexStatus(2, 1, 0, 1), store.status("a"))
            store.beginInventory("a") // Closing midway through a later scan is also harmless.
            store.stageTrack("a", second)
        }
        SqliteStore(database).use { store ->
            assertEquals(listOf(first, second), store.tracks("a").map { it.track })
            inventory(store, "a", second)
            assertEquals(listOf(second), store.pending("a"))
            assertEquals(listOf(first), store.pending("b"))
            inventory(store, "a")
            assertEquals(IndexStatus(0, 0, 0, 0), store.status("a"))
            assertEquals(IndexStatus(1, 0, 0, 1), store.status("b"))
            inventory(store, "a", first)
            assertEquals(listOf(first), store.pending("a"))
        }
        assertEquals(1, analysisRows(database))
    }

    @Test
    fun refreshAndFailurePreserveCompatibleResultsButRemainRetryable() = withDatabase { database ->
        SqliteStore(database).use { store ->
            inventory(store, "a", first, second)
            val measured = analysis("one")
            store.saveAnalysis("a", first, measured, original)
            assertEquals(listOf(second), store.pending("a"))
            assertEquals(listOf(first, second), store.pending("a", refresh = true))
            store.recordFailure("a", first, "refresh failed")
            store.recordFailure("a", second, "decode failed")
            assertEquals(IndexStatus(2, 1, 2, 2), store.status("a"))
            assertEquals(listOf(first, second), store.pending("a"))
            assertEquals(AnalyzedTrack(first, measured.withoutWaveforms(), original), store.tracks("a").first())
            assertEquals(measured, store.fullAnalysis("a", first.id))
            assertNull(store.fullAnalysis("a", second.id))
            assertEquals(
                listOf(IndexFailure(first.id, "refresh failed"), IndexFailure(second.id, "decode failed")),
                store.failures("a"),
            )
        }
        SqliteStore(database).use { store ->
            assertEquals(IndexStatus(2, 1, 2, 2), store.status("a"))
            assertEquals(analysis("one"), store.fullAnalysis("a", first.id))
            store.saveAnalysis("a", first, analysis("replacement"), AudioKind.RAW_STREAM)
            assertEquals(IndexStatus(2, 1, 1, 1), store.status("a"))
            assertEquals(listOf(second), store.pending("a"))
            assertEquals(AudioKind.RAW_STREAM, store.tracks("a").first().audioKind)
            assertEquals(listOf(IndexFailure(second.id, "decode failed")), store.failures("a"))
            assertTrue(store.failures("b").isEmpty())
        }
        assertEquals(2, analysisRows(database))
    }

    @Test
    fun inventoryInvalidatesChangedCandidatesAndIgnoresStaleWorkerResults() = withDatabase { database ->
        SqliteStore(database).use { store ->
            inventory(store, "a", first, second)
            store.saveAnalysis("a", first, analysis("one"), original)
            store.saveAnalysis("a", second, analysis("two"), original)

            val preferences = first.copy(starred = true, rating = 5)
            inventory(store, "a", preferences, second)
            assertTrue(store.pending("a").isEmpty())
            assertEquals(preferences, store.tracks("a").first().track)

            val revised = preferences.copy(revision = "r2")
            val resized = second.copy(size = 201)
            inventory(store, "a", revised, resized)
            assertEquals(listOf(revised, resized), store.pending("a"))
            store.saveAnalysis("a", first, analysis("stale"), original)
            store.recordFailure("a", second, "stale failure")
            assertEquals(IndexStatus(2, 0, 0, 2), store.status("a"))

            store.saveAnalysis("a", revised, analysis("new"), original)
            store.saveAnalysis("a", resized, analysis("new-two"), original)
            val retagged = resized.copy(title = "Updated generic metadata")
            inventory(store, "a", revised, retagged)
            assertEquals(listOf(retagged), store.pending("a"))
            inventory(store, "a", retagged)
            store.saveAnalysis("a", revised, analysis("removed"), original)
            store.recordFailure("a", revised, "removed failure")
            assertEquals(IndexStatus(1, 0, 0, 1), store.status("a"))
        }
        assertEquals(4, analysisRows(database))
    }

    @Test
    fun measurementsAreSharedByHashAndVersionButSourceAssociationsRemainIndependent() = withDatabase { database ->
        SqliteStore(database).use { store ->
            val other = first.copy(title = "Another source")
            inventory(store, "a", first)
            inventory(store, "b", other)
            store.saveAnalysis("a", first, analysis("shared", ANALYSIS_VERSION + 1), original)
            assertNull(store.tracks("a").single().analysis)
            assertEquals(listOf(first), store.pending("a"))

            val current = analysis("shared")
            store.saveAnalysis("b", other, current, AudioKind.RAW_STREAM)
            assertEquals(AnalyzedTrack(first, current.withoutWaveforms(), original), store.tracks("a").single())
            assertEquals(AnalyzedTrack(other, current.withoutWaveforms(), AudioKind.RAW_STREAM), store.tracks("b").single())
            assertEquals(current, store.fullAnalysis("a", first.id))
            assertEquals(current, store.fullAnalysis("b", other.id))
            store.saveAnalysis("a", first, current, original)
            assertTrue(store.pending("a").isEmpty())
            assertTrue(store.pending("b").isEmpty())
            assertEquals(2, analysisRows(database))
        }
    }

    @Test
    fun refreshWorkAndNamedStationsSurviveRestart() = withDatabase { database ->
        val state = RadioState(
            AnalyzedTrack(first, analysis("one"), original),
            played = listOf(PlayedTrack(second.id, 0.8)),
            generatedIds = listOf(first.id, second.id),
            lastPlayedId = second.id,
        )
        SqliteStore(database).use { store ->
            inventory(store, "a", first, second)
            store.saveAnalysis("a", first, analysis("one"), original)
            store.saveAnalysis("a", second, analysis("two"), original)
            store.beginInventory("a")
            store.stageTrack("a", first)
            store.stageTrack("a", second)
            val generation = store.finishInventory("a", refresh = true)
            assertEquals(listOf(first, second), store.pendingPage("a", generation, 2))
            store.saveAnalysis("a", first, analysis("one"), original)
            store.saveRadioState("a", "evening", state)
            assertEquals(IndexStatus(2, 2, 0, 1), store.status("a"))
        }
        SqliteStore(database).use { store ->
            inventory(store, "a", first, second)
            assertEquals(listOf(second), store.pending("a"))
            assertEquals(state, store.radioState("a", "evening"))
            assertNull(store.radioState("b", "evening"))
        }
    }

    @Test
    fun newerSameFingerprintInventoryRejectsStaleSuccessAndFailure() = withDatabase { database ->
        SqliteStore(database).use { older ->
            val oldGeneration = inventory(older, "a", first)
            assertTrue(older.claimTrack("a", first, oldGeneration))
            assertFalse(older.claimTrack("a", first, oldGeneration))
            SqliteStore(database).use { newer ->
                val newGeneration = inventory(newer, "a", first)
                assertTrue(newGeneration > oldGeneration)
                assertTrue(newer.claimTrack("a", first, newGeneration))
                assertTrue(newer.saveAnalysis("a", first, analysis("newer"), original, newGeneration))
                assertFalse(older.saveAnalysis("a", first, analysis("older"), original, oldGeneration))
                assertFalse(older.recordFailure("a", first, "stale", oldGeneration))
                assertEquals(analysis("newer"), newer.fullAnalysis("a", first.id))
                assertTrue(newer.failures("a").isEmpty())
                assertTrue(older.pendingPage("a", oldGeneration, 1).isEmpty())
            }
        }
        assertEquals(1, analysisRows(database))
    }

    @Test
    fun boundedClaimsPrioritizeHealthyWorkAndRotateFailuresAcrossGenerations() = withDatabase { database ->
        val third = CatalogTrack("3", "Three")
        SqliteStore(database).use { store ->
            val one = inventory(store, "a", first, second, third)
            assertTrue(store.pendingPage("a", one, 0).isEmpty())
            assertEquals(listOf(first), store.pendingPage("a", one, 1))
            assertTrue(store.claimTrack("a", first, one))
            assertTrue(store.recordFailure("a", first, "bad", one))
            assertEquals(listOf(second, third), store.pendingPage("a", one, 10))
            val two = inventory(store, "a", first, second, third)
            assertEquals(listOf(second), store.pendingPage("a", two, 1))
            assertTrue(store.claimTrack("a", second, two))
            store.recordFailure("a", second, "bad", two)
            val three = inventory(store, "a", first, second, third)
            assertEquals(listOf(third), store.pendingPage("a", three, 1))
            assertTrue(store.claimTrack("a", third, three))
            store.saveAnalysis("a", third, analysis("good"), original, three)
            val four = inventory(store, "a", first, second, third)
            assertEquals(listOf(first), store.pendingPage("a", four, 1))
            assertTrue(store.claimTrack("a", first, four))
            store.recordFailure("a", first, "still bad", four)
        }
        SqliteStore(database).use { store ->
            val five = inventory(store, "a", first, second, third)
            assertEquals(listOf(second, first), store.pendingPage("a", five, 2))
        }
    }

    @Test
    fun stationCompareAndSwapRejectsConcurrentCreationAndStaleUpdates() = withDatabase { database ->
        val initial = RadioState(AnalyzedTrack(first, analysis("one"), original))
        val updated = initial.copy(lastPlayedId = second.id)
        SqliteStore(database).use { firstStore ->
            SqliteStore(database).use { secondStore ->
                assertNull(firstStore.versionedRadioState("a", "station"))
                assertTrue(firstStore.saveRadioStateIfCurrent("a", "station", null, initial))
                assertFalse(secondStore.saveRadioStateIfCurrent("a", "station", null, updated))
                val revision = firstStore.versionedRadioState("a", "station")!!.revision
                assertTrue(secondStore.saveRadioStateIfCurrent("a", "station", revision, updated))
                assertFalse(firstStore.saveRadioStateIfCurrent("a", "station", revision, initial))
                assertEquals(StoredRadioState(updated, revision + 1), firstStore.versionedRadioState("a", "station"))
                firstStore.saveRadioState("a", "station", initial)
                assertEquals(StoredRadioState(initial, revision + 2), secondStore.versionedRadioState("a", "station"))
                assertTrue(secondStore.saveRadioStateIfCurrent("b", "station", null, updated))
                assertFalse(firstStore.saveRadioStateIfCurrent("a", "missing", revision, initial))
            }
        }
    }

    @Test
    fun aNewerInventorySupersedesAnOlderOneAcrossConnections() = withDatabase { database ->
        SqliteStore(database).use { older ->
            inventory(older, "a", first)
            older.beginInventory("a")
            older.stageTrack("a", second)
            SqliteStore(database).use { newer ->
                inventory(newer, "a", first.copy(revision = "new"))
                assertFailsWith<IllegalStateException> { older.finishInventory("a") }
                older.abortInventory("a")
                assertEquals(listOf(first.copy(revision = "new")), newer.pending("a"))
            }
        }
    }

    @Test
    fun reconciliationRollsBackUpdatesWhenMarkingRemovalsFails() = withDatabase { database ->
        SqliteStore(database).use { store ->
            inventory(store, "a", first, second)
            store.saveAnalysis("a", first, analysis("one"), original)
            store.beginInventory("a")
            store.stageTrack("a", first.copy(revision = "r2"))
            DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
                connection.createStatement().use {
                    it.executeUpdate(
                        """
                        CREATE TRIGGER fail_removal BEFORE UPDATE ON sonic_catalog
                        WHEN NEW.active = 0
                        BEGIN SELECT RAISE(ABORT, 'simulated inventory failure'); END
                        """.trimIndent()
                    )
                }
            }
            assertFailsWith<SQLException> { store.finishInventory("a") }
            store.abortInventory("a")
            assertEquals(listOf(first, second), store.tracks("a").map { it.track })
            assertEquals(IndexStatus(2, 1, 0, 1), store.status("a"))
        }
    }

    @Test
    fun refreshSchedulingAndInventoryPublicationAreAtomic() = withDatabase { database ->
        SqliteStore(database).use { store ->
            inventory(store, "a", first, second)
            store.saveAnalysis("a", first, analysis("one"), original)
            store.saveAnalysis("a", second, analysis("two"), original)
            store.beginInventory("a")
            store.stageTrack("a", first)
            DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
                connection.createStatement().use {
                    it.executeUpdate(
                        """
                        CREATE TRIGGER fail_refresh BEFORE UPDATE ON sonic_catalog
                        WHEN NEW.refresh_pending = 1
                        BEGIN SELECT RAISE(ABORT, 'simulated refresh failure'); END
                        """.trimIndent()
                    )
                }
            }
            assertFailsWith<SQLException> { store.finishInventory("a", refresh = true) }
            store.abortInventory("a")
            assertEquals(listOf(first, second), store.tracks("a").map { it.track })
            assertEquals(IndexStatus(2, 2, 0, 0), store.status("a"))
        }
    }

    @Test
    fun duplicateStagingFailsWithoutPublishingPartialInventory() = withDatabase { database ->
        SqliteStore(database).use { store ->
            inventory(store, "a", first, second)
            store.beginInventory("a")
            store.stageTrack("a", first)
            assertFailsWith<SQLException> { store.stageTrack("a", first) }
            store.abortInventory("a")
            assertEquals(listOf(first, second), store.pending("a"))
        }
    }

    private fun inventory(store: SqliteStore, source: String, vararg tracks: CatalogTrack): Long {
        store.beginInventory(source)
        tracks.forEach { store.stageTrack(source, it) }
        return store.finishInventory(source)
    }

    private fun analysis(hash: String, version: Int = ANALYSIS_VERSION) = AudioAnalysis(
        audioHash = hash,
        version = version,
        features = listOf(0.1, 0.2, 0.3),
        opening = listOf(0.1),
        closing = listOf(0.3),
        durationSeconds = 20.0,
        waveformPeak = listOf(0.5, 0.7),
        waveformLoudness = listOf(0.2, 0.4),
    )

    private fun AudioAnalysis.withoutWaveforms() = copy(waveformPeak = emptyList(), waveformLoudness = emptyList())

    private fun analysisRows(database: Path): Int =
        DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM sonic_analyses").use { rows ->
                    check(rows.next())
                    rows.getInt(1)
                }
            }
        }

    private fun withDatabase(block: (Path) -> Unit) {
        val directory = Files.createTempDirectory("sonic-store-test")
        try {
            block(directory.resolve("index.sqlite"))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
