# Analysis and storage

**Every discovery feature must run locally on a modest CPU-only media server.** Finishing a library backfill slowly is acceptable; requiring a powerful GPU, a cloud model, or enough RAM to hold a whole long track is not. Optional acceleration may shorten the wait. It must not unlock better radio, exclusive descriptors, or a different catalog of features.

## What to extract

Start with the server's existing six values: five normalized frequency-band energies and one overall energy measurement. They give us a cheap baseline, a way to keep existing libraries useful, and a comparison for anything more expensive. Similar loudness and frequency balance alone don't tell us whether two songs feel related.

| Representation | Candidate measurements | What they help answer |
|---|---|---|
| Rhythm and tonality | Tempo, beat positions and confidence, rhythmic complexity, chroma, key/mode, harmonic changes | Do the tracks share a pulse or harmonic character even across genre labels? |
| Dynamics and timbre | Integrated loudness, peaks, dynamic range, energy envelope, MFCCs, brightness, spectral contrast, harmonic/percussive balance | Will the transition feel abrupt? Is texture a stronger connection than tempo? |
| Structure | Opening, closing and representative sections, boundaries, repetition, energy and instrumentation over time | How does this track *end*, and what does the next one sound like *at its start*? |
| Learned audio embeddings | Compact music-model vectors for the whole track and selected sections | Which recordings or sections sound related even when simple measurements or tags disagree? |

Keep the waveform for display and the richer descriptors for ranking. The existing relative waveform loudness envelope is not a calibrated measure of integrated loudness. Represent uncertain measurements as uncertain: a tempo detector's best guess for an ambient intro shouldn't dictate the transition.

A 23-minute progressive-rock piece may open on piano, build into a dense middle section, and end quietly. Store bounded section summaries, with time ranges, rather than treating an average vector as the sound of every minute. Derive album representations from the **ordered tracks of a concrete edition**: overall sound, diversity, energy curve, opener and closer. Compare release groups for discovery and resolve the edition for playback. Artist summaries should represent a range rather than hide distinct periods or styles in a single average. Different masters may share musical traits while retaining distinct dynamics and identities.

### Model selection is open

Evaluate music representations such as MERT, musicnn, music-specific CLAP models (including text-to-music discovery), and models distributed through Essentia. These are candidates, not dependencies. Start with the smallest viable CPU model and compare it with the measurement-only baseline. ONNX Runtime on the JVM is a candidate where the model exports correctly; decoding and inference can have platform-specific implementations behind KMP interfaces.

Evaluate **the actual distributable model**: weights and runtime licenses, model size, CPU architecture and instruction requirements, peak resident memory, audio-hours processed per wall-clock hour, and listening quality. Measure quantized variants if they improve the tradeoff. An accelerator-only model or one that cannot fit the target server is not the default with a disclaimer; choose a model that fits.

## From scan to playable recommendations

1. **Identify the audio.** Preserve the server's existing decoded `pcm-v1` hash. Use native-rate, native-channel-order PCM for identity. Downmixing, resampling, or model preprocessing must not change that identity.
2. **Schedule missing work.** Import and rescan enqueue analysis by audio hash and analysis version. Backfill existing libraries as well as new imports. Start with one worker, bounded decode windows and inference batches, and a bounded thread budget that includes the decoder and inference runtime. Allow pausing, quiet hours, and prioritizing a requested track without blocking its playback.
3. **Compute outside database transactions.** Stream samples, aggregate section results, and periodically yield resources to playback and transcoding. Persist completed work in short transactions. Check that the source still matches before publishing a result. An interrupted job can retry without duplicating results; a broken file should not block the rest of the library.
4. **Serve partial libraries.** Use completed analysis as it arrives. While coverage is sparse, fall back to the existing descriptors, catalog relationships, and listener history. A radio request should neither decode audio synchronously nor wait for a library-wide reindex.
5. **Upgrade incrementally.** Keep a usable generation during reanalysis; only compare embeddings from compatible models and preprocessing. Switch retrieval to a new generation once it has adequate coverage. Progress, failures, and retries should be visible without needing to read server logs.

## SQL is the source of truth

When Sonic is embedded, all durable analysis data lives in Sparrow's **main SQLite or PostgreSQL database**. Standalone deployments can provide their own store with the same semantics. These are proposed logical records, not a finalized schema:

| Records | Identity and contents |
|---|---|
| Model and analyzer versions | Model identifier, weights/version, preprocessing and descriptor versions, vector dimensions and normalization. Enough information to decide which results are comparable. |
| Track analysis, embeddings, waveforms and segments | Key by decoded audio hash and analysis/model version; include segment range or identity for timed results. Store compact values with a documented encoding. |
| Album and artist summaries | Refer to their source track results and catalog identities. Recompute affected summaries after a tracklist, membership, or analysis change. |
| Analysis jobs and coverage | Pending/running/completed/failed work, attempt metadata, and progress; resumable after restart and safe under overlapping scans. |
| Listener profiles | Derived from one listener's statistics, versioned independently of the acoustic measurements. The original history remains authoritative. |

Retagging or moving unchanged audio shouldn't mean analyzing it again. Two editions containing identical decoded audio share measurements, **not** play counts, playlist entries, or edition preferences. Replacing the audio produces a new hash. Include the new authoritative tables in Sparrow's backup **and restore** paths for both database backends. Restoring SQL should restore the analysis even when the original audio isn't mounted at restore time.

For fast nearest-neighbor retrieval, evaluate a **rebuildable Lucene vector index (HNSW)** over the SQL embeddings; Server already uses Lucene for catalog search. Index by compatible analysis generation, filter out unavailable tracks, then rank the candidates for the listener and session. Keep an exact-search baseline for small libraries and for measuring approximate-search quality. Losing or rebuilding the index must never require decoding the music or rerunning the model. Neither PostgreSQL-specific vector extensions nor a separate vector service should be prerequisites.
