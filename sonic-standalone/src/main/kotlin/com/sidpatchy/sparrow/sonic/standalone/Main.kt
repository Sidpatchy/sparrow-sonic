package com.sidpatchy.sparrow.sonic.standalone

import com.sidpatchy.sparrow.opensubsonic.Credentials
import com.sidpatchy.sparrow.opensubsonic.OpenSubsonicClient
import com.sidpatchy.sparrow.opensubsonic.desktopHttpClient
import com.sidpatchy.sparrow.sonic.AnalyzedTrack
import com.sidpatchy.sparrow.sonic.PlayedTrack
import com.sidpatchy.sparrow.sonic.Recommendations
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

private val usage = """
    Sparrow Sonic — local CPU-only music analysis and discovery

    Commands:
      index [--refresh] [--limit N]       Scan and analyze an OpenSubsonic library
      status                             Show catalog and analysis coverage
      failures                           List retryable analysis failures
      analysis TRACK_ID                  Read full stored analysis and waveform
      catalog [--query TEXT] [--count N] List indexed track IDs and metadata
      similar TRACK_ID [--count N]        Find sonically related tracks
      path START_ID END_ID [--count N]    Find a gradual sonic path
      guest-dj TRACK_ID                   Find a related whole album
      shuffle [--current N] TRACK_ID ...  Reorder a queue (N is zero-based)
      radio [--seed TRACK_ID] [--heard TRACK_ID ...] [--count N]
                                        Generate a personal or seeded radio batch
      radio also accepts --played TRACK_ID FRACTION for partially heard tracks
      radio --station NAME               Start or continue a named station
      radio --station NAME --restart     Reset a station (optionally with --seed)

    Environment:
      SONIC_SOURCE     Required stable library/account label (e.g. navidrome-alice)
      SONIC_DB         Database path (default: sonic.sqlite)
      SONIC_URL        Required for index only; OpenSubsonic server base URL
      SONIC_API_KEY    API key, or set SONIC_USER and SONIC_PASSWORD
      SONIC_LEGACY_PASSWORD=true         Opt in to legacy password auth if required
      SONIC_ALLOW_INSECURE_LAN=true      Permit private-network HTTP explicitly
      SONIC_SCRATCH    Optional directory for one temporary audio file at a time

    The --heard and --played entries are ordered oldest to newest. Use the currently
    playing track as --seed, excluding it from the heard context. Results are JSON
    lines containing catalog tracks. No authentication is needed for local queries.
""".trimIndent()

private class UsageError(message: String) : IllegalArgumentException(message)
private class OperationIncomplete(message: String) : IllegalStateException(message)

private fun env(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }

private fun required(name: String): String = env(name) ?: throw UsageError("Set $name")

private class Options(args: List<String>) {
    private val values = args.iterator()

    fun hasNext(): Boolean = values.hasNext()

    fun next(): String = if (hasNext()) values.next() else throw UsageError("Missing argument")

    fun integer(min: Int, max: Int): Int =
        next().toIntOrNull()?.takeIf { it in min..max }
            ?: throw UsageError("Expected an integer between $min and $max")
}

fun main(args: Array<String>) {
    if (args.isEmpty() || args.first() in listOf("--help", "-h", "help")) {
        println(usage)
        return
    }
    try {
        runBlocking { execute(args.toList()) }
    } catch (failure: UsageError) {
        System.err.println(failure.message)
        System.err.println("Run sparrow-sonic --help for usage.")
        exitProcess(2)
    } catch (failure: OpenSubsonicConnector.ConnectorFailure) {
        System.err.println(failure.message)
        exitProcess(1)
    } catch (failure: OperationIncomplete) {
        System.err.println(failure.message)
        exitProcess(1)
    } catch (failure: Exception) {
        // Never print a remote exception's URL, which may contain authentication material.
        System.err.println("Sparrow Sonic failed (${failure.javaClass.simpleName}).")
        exitProcess(1)
    }
}

private suspend fun execute(args: List<String>) {
    val command = args.first()
    if (command !in setOf("index", "status", "failures", "analysis", "catalog", "similar", "path", "guest-dj", "shuffle", "radio")) {
        throw UsageError("Unknown command")
    }
    val options = Options(args.drop(1))
    val source = required("SONIC_SOURCE")
    val path = Path.of(env("SONIC_DB") ?: "sonic.sqlite").toAbsolutePath()
    if (command != "index" && !Files.isRegularFile(path)) {
        throw UsageError("Database does not exist; run index first")
    }
    if (command == "index") Files.createDirectories(path.parent)
    SqliteStore(path).use { store ->
        when (command) {
            "index" -> index(store, source, options)
            "status" -> {
                if (options.hasNext()) throw UsageError("status accepts no options")
                printStatus(store.status(source))
            }
            "failures" -> {
                if (options.hasNext()) throw UsageError("failures accepts no options")
                store.failures(source).forEach { failure ->
                    println("${Json.encodeToString(failure.trackId)}\t${Json.encodeToString(failure.message)}")
                }
            }
            "analysis" -> {
                val id = options.next()
                if (options.hasNext()) throw UsageError("analysis accepts one track ID")
                val analysis = store.fullAnalysis(source, id)
                    ?: throw UsageError("No current analysis for that track")
                println(Json.encodeToString(analysis))
            }
            "catalog" -> {
                var query = ""
                var count = 100
                while (options.hasNext()) {
                    when (options.next()) {
                        "--query" -> query = options.next()
                        "--count" -> count = options.integer(0, Int.MAX_VALUE)
                        else -> throw UsageError("Unknown catalog option")
                    }
                }
                printTracks(store.tracks(source).asSequence().filter { entry ->
                    val track = entry.track
                    listOf(track.id, track.title, track.artist, track.album).any {
                        it.contains(query, ignoreCase = true)
                    }
                }.take(count).toList())
            }
            "similar" -> {
                val seed = options.next()
                var count = 20
                while (options.hasNext()) {
                    when (options.next()) {
                        "--count" -> count = options.integer(0, 500)
                        else -> throw UsageError("Unknown similar option")
                    }
                }
                val tracks = store.tracks(source)
                if (tracks.none { it.track.id == seed }) throw UsageError("Unknown seed track")
                printTracks(Recommendations.similar(tracks, seed, count))
            }
            "path" -> {
                val start = options.next()
                val end = options.next()
                var count = 25
                while (options.hasNext()) {
                    when (options.next()) {
                        "--count" -> count = options.integer(2, 500)
                        else -> throw UsageError("Unknown path option")
                    }
                }
                val tracks = store.tracks(source)
                if (tracks.none { it.track.id == start } || tracks.none { it.track.id == end }) {
                    throw UsageError("Unknown path endpoint")
                }
                printTracks(Recommendations.path(tracks, start, end, count))
            }
            "guest-dj" -> {
                val seed = options.next()
                if (options.hasNext()) throw UsageError("guest-dj accepts one track ID")
                val tracks = store.tracks(source)
                if (tracks.none { it.track.id == seed }) throw UsageError("Unknown seed track")
                printTracks(Recommendations.guestDj(tracks, seed))
            }
            "shuffle" -> {
                var current = -1
                val ids = mutableListOf<String>()
                while (options.hasNext()) {
                    val arg = options.next()
                    if (arg == "--current") current = options.integer(-1, Int.MAX_VALUE)
                    else ids.add(arg)
                }
                if (current >= ids.size) throw UsageError("Current index is outside the queue")
                val byId = store.tracks(source).associateBy { it.track.id }
                val queue = ids.map { byId[it] ?: throw UsageError("Unknown queue track") }
                printTracks(Recommendations.smartShuffle(queue, current))
            }
            "radio" -> {
                var seed: String? = null
                var station: String? = null
                var restart = false
                var count = 25
                val context = mutableListOf<PlayedTrack>()
                while (options.hasNext()) {
                    when (options.next()) {
                        "--seed" -> seed = options.next()
                        "--station" -> station = options.next().takeIf { it.isNotBlank() }
                            ?: throw UsageError("Station name must not be blank")
                        "--restart" -> restart = true
                        "--heard" -> context.add(PlayedTrack(options.next()))
                        "--played" -> {
                            val id = options.next()
                            val fraction = options.next().toDoubleOrNull()?.takeIf { it in 0.0..1.0 }
                                ?: throw UsageError("Played fraction must be between 0 and 1")
                            context.add(PlayedTrack(id, fraction))
                        }
                        "--count" -> count = options.integer(1, 500)
                        else -> throw UsageError("Unknown radio option")
                    }
                }
                val tracks = store.tracks(source)
                if (seed != null && tracks.none { it.track.id == seed }) {
                    throw UsageError("Unknown seed track")
                }
                if (restart && station == null) throw UsageError("--restart requires --station")
                val stored = station?.let { store.versionedRadioState(source, it) }
                val state = if (seed == null && !restart) stored?.state else null
                val batch = if (state == null) Recommendations.startRadio(tracks, seed, context, count)
                    else Recommendations.continueRadio(tracks, state, context, count)
                if (station != null && !store.saveRadioStateIfCurrent(source, station, stored?.revision, batch.state)) {
                    throw OperationIncomplete("Station changed concurrently; no new batch was published.")
                }
                printTracks(batch.tracks)
            }
            else -> throw UsageError("Unknown command")
        }
    }
}

private suspend fun index(store: SqliteStore, source: String, options: Options) {
    var refresh = false
    var limit = Int.MAX_VALUE
    while (options.hasNext()) {
        when (options.next()) {
            "--refresh" -> refresh = true
            "--limit" -> limit = options.integer(0, Int.MAX_VALUE)
            else -> throw UsageError("Unknown index option")
        }
    }
    if (limit > 0) verifyAudioTools()
    val credentials = env("SONIC_API_KEY")?.let { Credentials.ApiKey(it) }
        ?: if (env("SONIC_LEGACY_PASSWORD") == "true") {
            Credentials.LegacyPassword(required("SONIC_USER"), required("SONIC_PASSWORD"))
        } else {
            Credentials.Password(required("SONIC_USER"), required("SONIC_PASSWORD"))
        }
    val url = required("SONIC_URL")
    val scratch = env("SONIC_SCRATCH")?.let { Files.createDirectories(Path.of(it)) }
    desktopHttpClient().use { http ->
        val client = OpenSubsonicClient(
            url, http, credentials, clientName = "SparrowSonic",
            allowInsecureLan = env("SONIC_ALLOW_INSECURE_LAN") == "true",
        )
        client.ping()
        val connector = OpenSubsonicConnector(source, client)
        val report = Indexer(store, scratchDirectory = scratch).index(connector, refresh, limit) { track, success ->
            val prefix = if (success) "Analyzed" else "Failed"
            System.err.println("$prefix ${Json.encodeToString(track.id)}")
        }
        printStatus(report.status)
        println("This run: ${report.succeeded}/${report.attempted} tracks analyzed")
        if (report.succeeded < report.attempted) {
            throw OperationIncomplete("Some analysis attempts were not completed. Use failures and rerun index to retry.")
        }
    }
}

private fun verifyAudioTools() {
    for (tool in listOf("ffmpeg", "ffprobe")) {
        val process = try {
            ProcessBuilder(tool, "-version")
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (_: java.io.IOException) {
            throw UsageError("Install $tool and put it on PATH")
        }
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw UsageError("Unable to run $tool; check your installation")
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}

private fun printStatus(status: IndexStatus) {
    println("Catalog: ${status.total}, analyzed: ${status.analyzed}, pending: ${status.pending}, failed: ${status.failed}")
}

private fun printTracks(tracks: List<AnalyzedTrack>) {
    tracks.forEach { println(Json.encodeToString(it.track)) }
}
