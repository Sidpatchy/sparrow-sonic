# Sparrow Sonic

Sparrow Sonic is the planned Kotlin Multiplatform (KMP) engine for music analysis and discovery in Sparrow. Its first product test is simple: **press Radio with no seed and enjoy four hours of music without tending a queue or maintaining a “liked music” playlist.** Its second is just as personal: press **Start Radio** during a track and hear a station that understands both that track and the music that led into it.

**Status:** Standalone Sonic indexes an OpenSubsonic library, analyzes audio on the CPU, and saves versioned results in SQLite. [Sparrow Server](https://github.com/Sidpatchy/sparrow-server) also embeds the engine for analysis and radio. In that deployment, an enabled Sonic instance can personalize stations from the signed-in listener's [playback evidence](docs/radio.md#learning-from-playback). Standalone clients can use the recommendation core without sending listening events to a server.

## Run standalone

Install JDK 25, `ffmpeg`, and `ffprobe`. Build with the sibling Sparrow SDK checkout (or publish its current artifacts to Maven Local first):

```sh
./gradlew :sonic-core:jvmTest :sonic-standalone:test :sonic-standalone:installDist
sonic=./sonic-standalone/build/install/sparrow-sonic/bin/sparrow-sonic

export SONIC_DB="$PWD/sonic.sqlite"
export SONIC_SOURCE=home-navidrome-alice
export SONIC_URL=https://music.example.com
export SONIC_API_KEY=your-api-key

"$sonic" index --limit 50
"$sonic" status
"$sonic" index
"$sonic" radio --count 25
"$sonic" catalog --query "Radiohead"
"$sonic" similar TRACK_ID
"$sonic" radio --seed TRACK_ID --heard PREVIOUS_ID --count 25
"$sonic" radio --station evening --count 15
"$sonic" radio --station evening --heard PLAYED_ID --count 15
```

Use `SONIC_USER` and `SONIC_PASSWORD` instead of an API key for servers that need password authentication. Loopback HTTP is supported; for a private network with HTTP, explicitly set `SONIC_ALLOW_INSECURE_LAN=true`. Use a distinct persistent `SONIC_SOURCE` label for each library/account combination. The database stores that label, catalog details and analysis, not the URL or credentials.

An index run reconciles the inventory before analyzing tracks sequentially. Potential removals are checked against a second complete enumeration before publishing them, since generic OpenSubsonic pagination does not guarantee a consistent snapshot. Re-run `index` to resume missing or failed work. `index --limit 0` refreshes the catalog without analyzing audio; `index --refresh` schedules rechecks for every track. You can combine `--refresh` with a limit and use ordinary `index` to resume the remaining rechecks after that. For generic servers, unchanged inventory metadata does not prove the audio is unchanged, so use `--refresh` after replacing files without changing their visible metadata. Set `SONIC_SCRATCH` to a directory with space for the largest audio file if the default temporary directory is too small. On constrained machines you can set a JVM heap limit with `JAVA_OPTS`, for example `JAVA_OPTS=-Xmx256m`; catalog size affects the memory required for recommendations. `failures` lists retryable failures; `analysis TRACK_ID` shows the full stored features and waveform. An index run that encounters incomplete analysis attempts reports progress and exits nonzero; completed results remain durable.

`catalog`, `similar`, `path`, `guest-dj`, `shuffle` and `radio` return ordered JSON lines containing catalog tracks. They need no live connection. Radio currently returns recommendation batches; it is not a player or a continuously running streaming service. Supply the current track as `--seed` and the heard sequence oldest to newest as repeated `--heard ID` or `--played ID FRACTION` options. A named `--station` preserves the original anchor and recent generated/played history in SQLite between invocations. Report only new listening observations for each continuation; an explicit seed or `--restart` starts a new station. More advanced descriptors, learned embeddings, and full listening-statistics integration remain part of the design.

## Libraries

- `sonic-core`: KMP common models, connector contract and recommendation logic; JVM audio analysis. The core can be embedded without the SDK or SQLite.
- `sonic-standalone`: JVM OpenSubsonic connector built on Sparrow SDK, SQLite persistence, indexing orchestration and command-line interface.

Run `./gradlew publishToMavenLocal` to publish the local `com.sidpatchy.sparrow:sonic-core` and `com.sidpatchy.sparrow:sonic-standalone` artifacts (version `0.1.0-SNAPSHOT`). Third-party JVM connectors can implement `SonicConnector` and pass their instance to the standalone `Indexer`; library consumers choose their own transport and source identity.

## Where it runs

- **In Sparrow Server by default.** Server embeds the Sonic JVM library and analyzes local music. All durable analysis belongs in the main Sparrow SQLite or PostgreSQL database, including embeddings. No second service, cloud account, vector database, or GPU is required.
- **On its own with another library.** Standalone Sonic uses connectors and local storage. Navidrome can use the OpenSubsonic connector; Jellyfin can use a compatible bridge or a native Jellyfin connector. A third party can add a source without forking the engine.
- **Inside another application.** An application can embed Sonic and supply its own catalog, audio access, and storage. A client that just wants radio can instead call the server through [Sparrow SDK](https://github.com/Sidpatchy/sparrow-sdk); it doesn't need to ship an analyzer.

The SDK **already contains OpenSubsonic** and Sparrow extensions. [Sparrow Player](https://github.com/Sidpatchy/sparrow-player) uses them today. Sonic extends that arrangement: first-party and third-party clients should have the same typed access to discovery, while the base player continues to work with a generic OpenSubsonic server.

## Design documents

| Document | What it covers |
|---|---|
| [Radio, shuffle, and listening history](docs/radio.md) | What each playback mode promises; how a queue shapes track radio; how the statistics engine can personalize a session. |
| [Analysis and storage](docs/analysis.md) | The audio measurements, CPU-only processing, album and section analysis, SQL ownership, and rebuildable search index. |
| [Architecture, connectors, and SDK](docs/architecture.md) | Project boundaries, deployment modes, third-party integrations, and proposed discoverable API families. |
| [Migration and evaluation](docs/migration.md) | What moves from Server, what stays compatible, delivery order, hardware benchmarks, and how to compare Sonic to Plex. |

The product and hardware requirements are decisions. Module splits, endpoint names for new features, model choices, and ranking weights are proposals. The deciding evidence for those choices is how the station sounds over a long session and how it runs on a modest media server.

## License

Sparrow Sonic is licensed under the [GNU Affero General Public License, version 3 only](LICENSE) (`AGPL-3.0-only`).
