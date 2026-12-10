# Radio, shuffle, and listening history

## Two ways to start

**Radio** needs no seed. Start in one coherent part of the listener's taste, find a good first track, and keep going. A listener who loves jazz and death metal has at least two good starting places; the mathematical average of those tastes may be a poor one. Favorites, ratings, and an imported liked playlist are useful evidence, but none is a prerequisite. For a new listener, pick a playable, musically coherent starting point from the library and learn from the session. Don't ask them to train a profile before they can listen.

**Start Radio** has an explicit seed: the track playing when the listener presses the button. Let that track finish uninterrupted. The first generated item is what plays *next*. The seed matters most; the tracks actually heard on the way to it tell us which aspect of that seed to follow. A client that supplies only a seed should still get good radio.

For example, start radio on *Everything in Its Right Place* after a run of sparse ambient tracks. Its space and sustained synth textures make sense as the thread to follow. Reach the same recording after a run of increasingly rhythmic electronic tracks and its repeating pulse is a better lead. Both stations should be recognizable as radio **for that recording**.

## Using the previous queue

1. **Take an ordered listening window, oldest to newest.** Keep track identity, order, and, when known, how much was heard and whether the listener skipped or deliberately jumped to another track. Weight recent, substantially heard tracks most. An upcoming entry, a restored queue entry that never played, and an unheard duplicate contribute no listening evidence.
2. **Retrieve playable candidates around the seed.** Use its overall sound and, when analyzed, how its ending might lead into a candidate's opening. The preceding queue helps rank plausible seed candidates; it doesn't get to replace the seed with a different one.
3. **Estimate what held steady and what changed.** The useful “line of best fit” might be a steady texture across changing tempos, or a gradual rise in energy across otherwise different tracks. Look for agreement across the ordered observations. With one observation there is no slope; with contradictory observations there is little reason to trust one. Don't extrapolate a straight line through arbitrary embedding coordinates and call it a musical trend.
4. **Honor a break in direction.** If the listener jumps from an acoustic set to a drum-and-bass track and presses Start Radio, that explicit choice outweighs the preceding run. With missing context, weak agreement, or incomplete analysis, rank from the seed and the evidence available.
5. **Use the trend for the opening, then let it decay.** A build in energy is a cue for the next transition, not an instruction to get louder for four hours. Continue considering the original seed, the last few transitions, and the session as a whole. Following only the last track lets a station wander away one reasonable step at a time.

The typed client operation should take a seed and *optional* ordered playback context. Context can come from the current device even if scrobbles haven't synced. Don't assume a server play queue is a listening log, or splice unrelated plays from another device into this sequence. Client and server should use the same convention for the seed so the currently playing track doesn't count twice.

## What the statistics engine contributes

Sonic answers **“what would sound right next?”** Listening statistics help answer **“which of those choices would this listener welcome today?”** Share acoustic analysis across listeners; keep listening events, profiles, and recommendation decisions scoped to the listener. The statistics engine remains responsible for interpreting history. Sonic should consume its results rather than introducing another definition of a play.

| Evidence | Use in radio | Limit |
|---|---|---|
| Stars, ratings, favorites, and linked liked tracks | Find trusted starting points and several distinct regions of taste. | A listener can love music they've never rated. An unstarred track is not a negative vote. |
| Dated plays, including linked Plex history | Estimate recency, resurfacing opportunities, and repeated listening patterns. | Use actual timestamps. Imported lifetime counts establish familiarity, not *when* the album was last heard. |
| Historical counts and imported ratings | Supply a useful first session after migration. | Use the statistics engine's reconciliation of aggregate counts and events; don't add the same plays twice. Unmatched history does not make a missing track playable. |
| Skips, completions, and replays, when observed | Adapt the next few picks. Several skips can suggest a change of direction. | One skip means “not now”; uninterrupted playback isn't a string of likes. Missing feedback is unknown. |
| Session tracks and selected editions | Avoid loops, spread artists out, honor the edition the listener chose. | Exact audio can share analysis without merging editions, track IDs, or play histories. |

In a long station, keep enough session history to notice the same artists, recordings, or sonic neighborhoods recurring too often. Balance familiar anchors with tracks the listener would not think to queue. In a small library, relax variety preferences gracefully rather than stalling. Optional controls could favor familiar or undiscovered music, steady or adventurous transitions, calm or energetic selections, or recently played versus forgotten records. Radio should work with none of those controls touched.

An explanation should describe the evidence that mattered, for example: “Its opener keeps the pulse of the last track, and you haven't played this album in a year.” Only give the second reason if there is dated evidence for it.

## Learning from playback

When Sparrow Server advertises `sparrowTasteProfile`, a player can report how a track was selected, how much was actually heard, and how playback ended. A tap on a track in **Back To** is evidence of a deliberate replay; other tracks displayed in that list are not evidence of anything. Report audible milliseconds rather than the playhead position: seeking to the end of a track isn't the same as hearing it. Use a stable event ID on retries so a lost response never grants a replay extra weight.

The sequence that works for one evening and the listener's longer-term tastes are related but distinct. A skip after five seconds and a skip during the outro are different observations. Sustained listening is strong evidence for a station's direction, while an individual track the station happened to play deserves less credit than an explicitly selected replay. A region of the library with little feedback remains an opportunity for discovery, not a dislike. For seeded radio, listener evidence breaks ties among plausible matches; it doesn't replace the original seed or the recent session context.

The account view reports observed event, track and session counts alongside total listening and radio time. These counters don't count a second play for the scrobble associated with the same observation. Older clients that only scrobble can still contribute a weaker signal through their dated listening history; the server cannot infer skips or distinguish deliberate replays from their scrobbles alone.

In **Settings → Account → Listener profile**, the recording bars show the strongest positive signals from the last 180 days. Their length combines preference and confidence. The genre chart groups those signals across all available genre-tagged recordings, including recordings outside the displayed top six. Neither chart is a prediction of the next station queue: the seed and the current session still matter.

The engine accepts precomputed, listener-specific evidence through `TasteLearning.scores`, `Recommendations.startPersonalRadio`, and `Recommendations.continuePersonalRadio`. Catalog analysis can be shared; the caller must supply evidence from just one listener. The ordinary radio API remains available to callers without playback data. Sparrow Server owns persistence, authentication, and reset; Sparrow SDK provides the reporting and profile calls. Resetting the learned profile preserves ratings, favorites, and listening history.

Learning reuses stored descriptors. It scores related sounds against at most 32 representative recordings per request and doesn't decode audio on playback. In a development check with 30,000 synthetic analyzed tracks and 3,000 track summaries, the JVM computed listener scores in 0.18 seconds and ranked a 15-track seeded batch in another 0.68 seconds on one logical CPU with a 128 MiB heap. This measures in-memory ranking, not database time or listening quality.

## What each playback mode promises

| Mode | Selection and ordering |
|---|---|
| Regular shuffle | Randomize entries in the chosen set. Keep ordinary random playback available independently of analysis. |
| Smart shuffle | Reorder only the unplayed entries of the chosen queue to balance flow, variety, and repeat spacing. Preserve the current track, played prefix, membership, and intentional duplicates. |
| Album shuffle | Choose an order for the selected **whole albums** using their transitions; retain each album's track order. |
| Track / artist radio | Go outside the queue to sustain a station anchored to the seed track or to the artist's range of sounds. |
| Album radio / Guest DJ | Choose another whole album using both the album's sound and how the last track leads into the next opener. Resolve the listener's preferred available edition and play it in order. Existing album Guest DJ is the baseline. |
| Sonic path | Given a start and an end, find a sequence with plausible intermediate steps that arrives at the requested destination. Unlike radio, it has a fixed endpoint. |
| Similar music and mixes | Surface related tracks, albums, or artists; use taste clusters for daily mixes, familiar sounds for discovery mixes, and measured or inferred characteristics for mood and energy mixes. Multi-seed discovery is also a candidate. |
| Queue continuation | When enabled, let the explicit queue finish, then use what was actually heard to continue it. Never silently interleave generated tracks with a hand-built upcoming queue. |

“Radio” here means generated playback from the music library. OpenSubsonic internet radio stations are a separate feature. Standard random-song requests should also keep their existing meaning; a generic client must not get personalized sequencing where it asked for randomness.

The first listening milestone is seedless Radio, followed by the same-seed/different-queue test. See [migration and evaluation](migration.md) for how to judge both against a real library.
