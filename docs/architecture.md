# Architecture, connectors, and SDK

## Ownership and deployment

| Project | Owns | How it is used |
|---|---|---|
| **Sparrow Sonic** | Audio analysis, similarity, paths, recommendation and sequencing rules, connector contracts, and standalone operation | Platform-independent ranking and contracts in KMP common code; platform-specific decoding, inference and storage adapters where needed. |
| **Sparrow Server** | Catalog identities and availability, source audio access, SQL migrations/transactions/backups, authenticated API, listener statistics and edition preferences | Bundles Sonic's JVM artifact and calls it in-process from Java. Passes catalog and listener data to Sonic, persists its results, and serves them to clients. No HTTP round trip to itself. |
| **Sparrow SDK** | OpenSubsonic transport, authentication, discovery, typed requests/responses, protocol errors, and Sparrow-specific client APIs | Independent of player UI, audio decoding, and inference. A third party can build a Navidrome client using only the SDK's `opensubsonic` module. |
| **Sparrow Player** | Playback, user actions, local queue and observed session context | Uses the same public SDK contracts as other clients. Asks for server-ranked results and supplies the listening context it actually knows. |

The engine can be embedded without taking an SDK dependency. **Sonic's remote connectors build on Sparrow SDK.** That distinction avoids two implementations of OpenSubsonic as well as a circular dependency between the SDK and the engine.

Proposed boundaries within this repo are a core analysis/recommendation library; a public connector interface; built-in OpenSubsonic and enhanced Sparrow connectors; and standalone storage and a runner (optionally a headless service for several clients). These are responsibilities, not a commitment to one Gradle module per row. Embedded Server uses local catalog/audio and SQL adapters; another application can supply its own. The SDK currently targets desktop JVM and browser Wasm. An SDK client running in a browser does not imply that JVM inference or every standalone connector runs there.

## Building a connector

A minimal source supplies a stable source identity, paged inventory with source-scoped track IDs and metadata, and authorized access to decodable audio. Source IDs, track IDs and decoded audio hashes serve different purposes: two libraries can use the same track ID, and two files can decode to the same audio. If a source can only provide a transcode, record what was analyzed; don't pass it off as the original audio's verified hash.

Optional capabilities include incremental changes and removals, verified original-audio identity, release groups and editions, listener history and ratings, playlist writes, native recommendations, and versioned analysis read/write. Discover capabilities for the actual connection. A missing optional capability should reduce the integration to what the source offers, not prevent independent analysis.

| Source | Catalog and analysis | Where results live |
|---|---|---|
| Sparrow, embedded | Direct catalog and local audio access; no connector credentials or network hop needed | Main Sparrow database |
| Sparrow, remote | OpenSubsonic through the SDK plus advertised Sparrow extensions for richer identities, deltas, editions, and authorized analysis exchange | Sparrow database when supported; otherwise standalone store |
| Navidrome or another OpenSubsonic source | Use SDK browsing and authorized audio access; reconcile paged snapshots when there is no change feed | Standalone store; write playlists only when the account and source support it |
| Jellyfin | The generic connector needs an actual Subsonic-compatible bridge. A native connector can instead translate Jellyfin's catalog, auth, and audio API. | Standalone store unless the connector supports persistence |
| Other sources | A local-files, Plex, or Emby connector can implement the same contracts without changing the engine | Connector/host-supplied store |

For a reconciled snapshot, infer removals only after a completed inventory; an interrupted scan is not a mass deletion. Respect source permissions for streams and originals. Fetch authenticated audio URLs when needed rather than persisting secrets in the analysis database.

### Standalone implementation contracts

The KMP core now exposes `com.sidpatchy.sparrow.sonic.SonicConnector`:

```kotlin
interface SonicConnector {
    val sourceId: String
    fun tracks(): Flow<CatalogTrack>
    suspend fun copyAudio(
        track: CatalogTrack,
        write: suspend (ByteArray) -> Unit,
    ): AudioKind
}
```

`tracks()` must enumerate the complete available catalog, with unique source-scoped track IDs. Throw if enumeration fails. The caller may enumerate again to confirm apparent removals. `copyAudio()` must deliver one complete audio object in bounded byte chunks, returning `ORIGINAL` for an original download and `RAW_STREAM` for stream-derived audio. If a transfer fails after writing begins, raise the failure instead of appending another representation to the partial transfer.

The JVM standalone library supplies `OpenSubsonicConnector(sourceId, client)`, where `client` is the existing Sparrow SDK `OpenSubsonicClient`, and can run any connector against its SQLite store:

```kotlin
import com.sidpatchy.sparrow.sonic.*
import com.sidpatchy.sparrow.sonic.standalone.*
import java.nio.file.Path

suspend fun startStation(connector: SonicConnector): RadioBatch =
    SqliteStore(Path.of("sonic.sqlite")).use { store ->
        Indexer(store).index(connector, limit = 100)
        Recommendations.startRadio(store.tracks(connector.sourceId), count = 15)
    }
```

`Recommendations.continueRadio()` takes the returned `RadioState` and new, ordered `PlayedTrack` observations. Each batch is limited to 500 tracks. The state holds up to 128 played observations and 512 distinct generated IDs, so a large preceding batch can still be avoided. Generated IDs remain separate from the tracks actually heard. The core also exposes `similar`, `path`, `similarArtists`, `guestDj`, and `smartShuffle`. Preferred editions and available catalog scope remain the host's responsibility.

## The public SDK contract

The two existing KMP artifacts are `com.sidpatchy.sparrow:opensubsonic` and `com.sidpatchy.sparrow:sparrow-extensions`. The latter exports the former and wraps the **same connection**. The base player uses standard operations for normal browsing and playback, discovers extensions with `getOpenSubsonicExtensions`, and enables optional features such as editions when advertised. Preserve that model for Sonic. A proposed `sparrow-sonic-extensions` artifact would be part of **Sparrow SDK**, with no inference runtime; grouping the new APIs does not require moving or breaking existing SDK methods.

`sparrow-extensions` includes `SonicClient`. On servers advertising `sparrowTasteProfile` v1, it can report listening events, inspect the authenticated listener's totals, and reset their learned evidence. Sparrow Server stores those events in its main database, combines them with dated listening history, and passes listener-specific summaries to the shared ranking core. Player queues undelivered reports under the originating account and retries with their original IDs. See [Learning from playback](radio.md#learning-from-playback) for the difference between a station suggestion and a play.

### Proposed discoverable extension families

| Family (working name) | Operations it would expose |
|---|---|
| `sparrowSonicIndex` | Page through inventory; get stable audio identity, additions, changes and removals; find missing analysis and report coverage. |
| `sparrowSonicAnalysis` | Discover supported models and original audio properties; read versioned results; submit compatible external analysis when authorized. |
| `sparrowSonicDiscovery` | Seedless and seeded radio, station continuation, smart shuffle, related tracks/albums/artists, sonic paths, album transitions, Guest DJ, clusters, multi-seed and mood/tempo/energy discovery. Existing endpoints remain usable. |
| `sparrowSonicManagement` | Inspect progress, schedule indexing, register analyzers, retry failures and manage model upgrades/reanalysis with appropriate permissions. |

Each family should advertise supported versions independently. Select a version the SDK understands, and handle missing capabilities explicitly. An ordinary listener starting radio doesn't need access to submit vectors or manage jobs. When implementing these families, publish the wire contract in Server's `openapi.yaml` and provide typed SDK calls so clients don't hand-build requests, parse envelopes, or invent their own ranking logic.

For example, **start track radio** needs the seed and accepts ordered, optional played-track context: track IDs, sequence, and available playback evidence. A continuation should return playable IDs in order and enough session state to continue without restarting the station or duplicating a batch on retry. Seedless radio needs no playlist or seed. These are intended semantics, not shipped endpoint names or response schemas. A generic client can use existing OpenSubsonic methods; standalone Sonic can supply local recommendations even when the source advertises none of these new families.
