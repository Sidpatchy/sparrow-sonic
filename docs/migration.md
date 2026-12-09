# Migration and evaluation

## Start with the implementation that exists

The first implementation milestone is to extract Sparrow's working behavior into this repository, not build a second engine alongside it. Paths in the table are relative to the named sibling repo. Server Java files below are in `src/main/java/com/sidpatchy/sparrow/server/`.

| Existing location | What to move or preserve |
|---|---|
| Server: `Audio.java`, `EditionImporter.java` | Extract the six-value acoustic measurement and preserve the `pcm-v1` decoded identity. The importer keeps responsibility for ingesting the edition and tracking catalog identity. `TagWriteback.java` verifies unchanged audio with the same hash. Preserve identical hash output byte-for-byte. |
| Server: `LibraryExperience.java`, `Waveforms.java` | Move sample-to-peak and loudness-envelope calculations. Keep catalog/file validation, hash/version lookup, transactional storage, and HTTP response mapping in the server adapter. Reuse stored waveforms; the current display contract has 96 peaks and 512 relative loudness samples. |
| Server: `Sonic.java` | Extract similar-track ranking, path selection, artist similarity, and next-album selection from their SQL queries. Server supplies available candidates, resolves edition preferences, and maps selected identities to concrete ordered tracklists. |
| Server: `Browsing.java`, `Server.java`, `openapi.yaml` | Existing callers include similar-song and artist-info routes, `getSonicSimilarTracks`, `findSonicPath`, `getSparrowGuestDJ`, and `getSparrowWaveform`. Keep routes, discovery, parameters, envelopes, bounds, and errors compatible while delegating calculations. Do not move unrelated browsing, internet radio, or queue storage into Sonic. |
| Server: `Audio.ffmpeg`, streaming and recognition callers | FFmpeg process helpers also serve transcoding, HLS, downloads, and fingerprint recognition. Separate acoustic calculation from those responsibilities; moving Sonic shouldn't change playback or tag verification. |
| SDK and Player | Keep `OpenSubsonicClient.similarTracks()` and `SparrowClient.guestDj()` available. The player's existing album mix uses the first song as a similarity seed when `sonicSimilarity` is advertised. That's a useful baseline, not yet a continuous, queue-aware station. |

The first extraction should reproduce existing results: similar tracks ranked from the six values by Euclidean distance, paths including their endpoints, and Guest DJ choosing another album with the listener's edition preference and order intact. Use Server's `EditionPlaybackTest.java`, `ImportIntegrationTest.java`, and OpenAPI contract checks as starting points. Keep API compatibility when the ranking later improves; today's exact rankings are an extraction baseline, not a permanent product promise.

## Delivery sequence

1. **Extract and embed.** Move the calculations to Sonic's KMP project, wire its JVM artifact into Server, and exercise the existing API through the SDK. Compare old/new outputs on the same tracks, including tag-only edits, identical audio on different editions, and different masters. Other clients must still work without new extensions.
2. **Make existing libraries first-class.** Migrate/reuse existing audio hashes, `track.sonic_features`, and `track_waveform` results as versioned baselines. Add the resumable queue and authoritative SQL records on SQLite and PostgreSQL. Test concurrent rescans, interruptions, and backup/restore followed by rebuilding the search index without reanalysis.
3. **Ship the first listening milestone.** Deliver seedless personal radio through one public SDK operation and the player's Radio button. Integrate listener statistics, diverse candidate selection, and continuity across batches. It must work with no likes, sparse history, and a partially analyzed library.
4. **Make Start Radio contextual.** Add ordered optional playback context and session-aware ranking. Test the same seed after different queues, including an explicit change of direction. Follow with smart shuffle, whole-album radio, and queue continuation using the same analysis and ranking components.
5. **Prove richer analysis and portability.** Compare section analysis, CPU-friendly embeddings, and search strategies against the baseline; adopt them where they earn their cost. Exercise the standalone connector against a real generic OpenSubsonic source, and verify capability fallback and a third-party connector that doesn't know Sparrow's schema.

## How we decide whether it's better

The ambition is to beat Plex on the same music, not to ship the largest feature vector. Keep two baselines: the current Sparrow engine for regressions, and the listener's actual Plex experience for the product comparison. Use identical playable libraries and comparable history where possible. Compare blind excerpts for transition quality **and** complete sessions for fatigue; a great first pair of tracks says little about hour four.

| Trial | What to listen for or verify |
|---|---|
| **Four-hour Radio** | Start without a seed or curated playlists. Compare with reaching for Plex's liked playlist or starting its radio. Record interventions, station restarts, repeated artists/recordings, welcome rediscoveries, and which option the listener voluntarily chooses next time. No single skip or skip-free session proves preference. |
| **Same seed, different histories** | Play one seed after a textural sequence and after a rhythmic one. The openings should be distinguishable by ear and both should fit the seed. With an incoherent queue or no context, the seed still wins. A rising-energy sequence should not drive endless escalation. |
| **Album flow** | Compare transitions from an actual album closer to the next opener, especially for long or multi-section pieces. Check the preferred available edition and disc/track order. Distinguish a satisfying transition from superficial loudness matching. |
| **Discovery and control** | Look for credible cross-genre neighbors, underplayed music and options outside the most-played artists. Check whether explanations match the evidence and whether discovery controls audibly change choices. Smart shuffle must preserve queue membership, including duplicates. |
| **Sparse or awkward data** | Start with no stars, no history, undated Plex counts, partial coverage, or a small library. Verify useful playback, no invented dates, no cross-listener history, and no unavailable tracks. |
| **CPU-only endurance** | On a representative modest media server with GPU disabled, measure peak process memory (including decoder/inference), analysis time per audio-hour, index size, request latency, and playback startup under load. Include long tracks, concurrent transcoding, and restart during backfill. Every feature must complete within the hardware's resources even if analysis takes longer than real time. |

Open decisions include the reference hardware and measured budgets, model and redistribution license, segment scheme, index parameters, ranking weights, and final extension schemas. Record the library size, analysis coverage, model/version, and hardware alongside results so comparisons can be repeated. Prefer the simpler CPU implementation whenever a more expensive one doesn't produce a listening improvement.

## First standalone implementation: verification

The standalone baseline ports the legacy acoustic calculations, adds opening and closing vectors and waveform calculation, and persists its own versioned SQLite index. Its SDK-backed connector, indexing, and recommendations have been exercised with a synthetic OpenSubsonic HTTP fixture, including a paginated catalog, denied original downloads with raw-stream fallback, partial indexing followed by resume, and persisted radio continuation.

An initial CPU-only endurance check analyzed a synthetic 23-minute, 96 kHz stereo FLAC (155.1 MiB) using JDK 25 and FFmpeg 9.0.2. The analyzer and its child processes were restricted to one logical CPU with `taskset`; the JVM had a 64 MiB heap limit. It completed in **16.2 seconds**, with a maximum resident set size of 80,404 KiB reported by GNU `time`. That is a measurement of the current DSP baseline on the development host, not a total-system memory budget or a prediction for other CPUs or neural models. Real-library search performance, concurrent server playback, and head-to-head Plex listening tests are still outstanding.

A separate in-memory ranking check used 30,000 synthetic analyzed tracks, one logical CPU, and a 128 MiB JVM heap. A 25-track contextual radio batch took **0.81 seconds**, and smart shuffle reordered all 30,000 entries in **1.39 seconds** with no lost entries. This measures ranking without database or network I/O. Smart shuffle uses a bounded candidate sample in large queues rather than quadratic exhaustive search. The numbers are preliminary performance checks, not judgments of musical quality.
