package com.sidpatchy.sparrow.sonic

/** One listener's net preference for a catalog ID: signed evidence [-1, 1], confidence [0, 1]. */
data class TrackTaste(val trackId: String, val evidence: Double, val confidence: Double)

object TasteLearning {
    // A fixed budget of local exemplars keeps scoring linear in library size. Once full,
    // more distant observations still contribute to direct, artist and genre evidence.
    private const val MAX_EXEMPLARS = 32
    private const val MERGE_DISTANCE = 0.12
    private const val SUPPORT_DISTANCE = 0.30

    private class Votes {
        var total = 0.0
        var confidence = 0.0

        fun add(taste: TrackTaste) {
            total += taste.evidence.coerceIn(-1.0, 1.0) * taste.confidence.coerceAtMost(1.0)
            confidence += taste.confidence.coerceAtMost(1.0)
        }

        // One neutral pseudo-observation tempers extrapolation from a single rating.
        fun estimate() = total / (1.0 + confidence)
    }

    private class Exemplar(val analysis: AudioAnalysis, val votes: Votes = Votes())

    /**
     * Sparse per-ID scores in [-1, 1]; a missing score is neutral. Supply one catalog
     * and one listener's summarized evidence. For repeated IDs the last valid summary wins.
     * No profile or acoustic data is retained between calls.
     */
    fun scores(catalog: List<AnalyzedTrack>, evidence: List<TrackTaste>): Map<String, Double> {
        if (catalog.isEmpty() || evidence.isEmpty()) return emptyMap()
        val direct = mutableMapOf<String, TrackTaste>()
        for (taste in evidence) {
            if (taste.evidence.isFinite() && taste.confidence.isFinite() && taste.confidence > 0.0) {
                direct[taste.trackId] = taste
            }
        }
        val artists = mutableMapOf<String, Votes>()
        val genres = mutableMapOf<String, Votes>()
        val exemplars = mutableListOf<Exemplar>()
        for (track in catalog) {
            val taste = direct[track.track.id] ?: continue
            Recommendations.artistKey(track)?.let { artists.getOrPut(it, ::Votes).add(taste) }
            genreKey(track)?.let { genres.getOrPut(it, ::Votes).add(taste) }
            val analysis = track.analysis ?: continue
            if (analysis.features.isEmpty() || !analysis.features.all(Double::isFinite)) continue
            val exemplar = nearest(exemplars, analysis, MERGE_DISTANCE)?.first
                ?: if (exemplars.size < MAX_EXEMPLARS) Exemplar(analysis).also(exemplars::add) else null
            exemplar?.votes?.add(taste)
        }

        return buildMap {
            for (track in catalog) {
                val artist = artists[Recommendations.artistKey(track)]?.estimate() ?: 0.0
                val genre = genres[genreKey(track)]?.estimate() ?: 0.0
                val local = track.analysis?.let { nearest(exemplars, it, SUPPORT_DISTANCE) }
                val acoustic = local?.let { (exemplar, distance) ->
                    exemplar.votes.estimate() * (1.0 - distance / SUPPORT_DISTANCE)
                } ?: 0.0
                val inferred = .20 * artist + .25 * genre + .55 * acoustic
                val taste = direct[track.track.id]
                val confidence = taste?.confidence?.coerceAtMost(1.0) ?: 0.0
                val score = (taste?.evidence?.coerceIn(-1.0, 1.0) ?: 0.0) * confidence +
                    inferred * (1.0 - confidence)
                if (score != 0.0) put(track.track.id, score.coerceIn(-1.0, 1.0))
            }
        }
    }

    private fun genreKey(track: AnalyzedTrack) = track.genre?.trim()?.takeIf(String::isNotEmpty)?.lowercase()

    private fun nearest(exemplars: List<Exemplar>, analysis: AudioAnalysis, radius: Double): Pair<Exemplar, Double>? {
        var best: Exemplar? = null
        var bestDistance = radius
        for (exemplar in exemplars) {
            if (exemplar.analysis.version != analysis.version) continue
            val distance = Recommendations.distance(exemplar.analysis.features, analysis.features) ?: continue
            if (distance < bestDistance) {
                bestDistance = distance
                best = exemplar
            }
        }
        return best?.let { it to bestDistance }
    }
}
