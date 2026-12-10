package com.sidpatchy.sparrow.sonic

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmOverloads

@Serializable
data class CatalogTrack(
    val id: String,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val albumId: String? = null,
    val artistId: String? = null,
    val durationSeconds: Int = 0,
    val disc: Int = 0,
    val position: Int = 0,
    val size: Long? = null,
    val revision: String? = null,
    val starred: Boolean = false,
    val rating: Int? = null,
)

@Serializable
enum class AudioKind { ORIGINAL, RAW_STREAM }

const val ANALYSIS_VERSION = 1

@Serializable
data class AudioAnalysis(
    val audioHash: String,
    val version: Int,
    val features: List<Double>,
    val opening: List<Double> = emptyList(),
    val closing: List<Double> = emptyList(),
    val durationSeconds: Double = 0.0,
    val waveformPeak: List<Double> = emptyList(),
    val waveformLoudness: List<Double> = emptyList(),
)

@Serializable
data class AnalyzedTrack @JvmOverloads constructor(
    val track: CatalogTrack,
    val analysis: AudioAnalysis?,
    val audioKind: AudioKind? = null,
    val genre: String? = null,
)

/** A source-scoped catalog and authorized access to its audio. */
interface SonicConnector {
    /** Persistent library/account identity; it must not contain credentials. */
    val sourceId: String

    /**
     * A complete inventory of available tracks with unique IDs. Each collection must perform
     * a fresh enumeration; callers may collect twice to verify apparent removals.
     * Throw rather than return a partial successful inventory.
     */
    fun tracks(): Flow<CatalogTrack>

    /**
     * Write one complete audio object in bounded chunks. Return its provenance only after
     * successful transfer. If writing has begun, a later failure must be reported rather than
     * appending a fallback representation.
     */
    suspend fun copyAudio(track: CatalogTrack, write: suspend (ByteArray) -> Unit): AudioKind
}

/** Playback evidence in chronological order; fractions are clamped to [0, 1]. */
@Serializable
data class PlayedTrack(val id: String, val fraction: Double = 1.0)

/**
 * Immutable station continuation. The original acoustic anchor stays fixed even if the
 * catalog changes; a missing or unusable analysis can be filled from that same track ID.
 * The engine retains up to 128 actual playback events and 512 distinct generated IDs,
 * oldest to newest. Generated IDs are repeat-avoidance evidence, never
 * playback evidence. lastPlayedId records the latest substantially heard track since
 * the station started, if one is known.
 */
@Serializable
data class RadioState @JvmOverloads constructor(
    val anchor: AnalyzedTrack?,
    val played: List<PlayedTrack> = emptyList(),
    val generatedIds: List<String> = emptyList(),
    val lastPlayedId: String? = null,
    val variety: Int = 1,
    val artistGap: Int = 0,
    /** Older saved states have unknown origin and conservatively retain seeded weighting. */
    val seedless: Boolean = false,
)

data class RadioBatch(val tracks: List<AnalyzedTrack>, val state: RadioState)
