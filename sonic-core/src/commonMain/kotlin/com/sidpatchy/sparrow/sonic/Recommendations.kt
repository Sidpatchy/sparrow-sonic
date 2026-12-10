package com.sidpatchy.sparrow.sonic

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Exact-search recommendation rules over the caller's available catalog.
 * Track IDs are source-scoped; callers supply a single catalog and any preferred editions.
 */
object Recommendations {
    /** Legacy Euclidean distance. Empty, incompatible or non-finite vectors have no distance. */
    fun distance(first: List<Double>, second: List<Double>): Double? {
        if (first.isEmpty() || first.size != second.size) return null
        var sum = 0.0
        for (i in first.indices) {
            val difference = first[i] - second[i]
            sum += difference * difference
        }
        return sqrt(sum).takeIf { it.isFinite() }
    }

    /** Legacy similarity (one is identical, zero is least similar). */
    fun similarity(first: List<Double>, second: List<Double>): Double? =
        distance(first, second)?.let { (1.0 - it / 2.0).coerceAtLeast(0.0) }

    /** Legacy nearest neighbors; only comparable whole-track analyses participate. */
    fun similar(tracks: List<AnalyzedTrack>, seedId: String, count: Int): List<AnalyzedTrack> {
        if (count <= 0) return emptyList()
        val seed = tracks.firstOrNull { it.track.id == seedId } ?: return emptyList()
        return tracks.distinctBy { it.track.id }
            .filter { it.track.id != seedId }
            .mapNotNull { candidate -> acousticDistance(seed, candidate)?.let { candidate to it } }
            .sortedWith(compareBy({ it.second }, { it.first.track.id }))
            .take(count)
            .map { it.first }
    }

    /**
     * Legacy path through equally spaced points between the two endpoint vectors.
     * Count includes the endpoints, which are retained even when count is less than two.
     * Returns an empty list if the endpoints do not have comparable analyses.
     */
    fun path(tracks: List<AnalyzedTrack>, startId: String, endId: String, count: Int): List<AnalyzedTrack> {
        val byId = tracks.distinctBy { it.track.id }.associateBy { it.track.id }
        val start = byId[startId] ?: return emptyList()
        val end = byId[endId] ?: return emptyList()
        if (acousticDistance(start, end) == null) return emptyList()
        if (startId == endId) return listOf(start)
        val first = start.analysis!!.features
        val last = end.analysis!!.features
        val candidates = byId.values.filter {
            it.track.id != startId && it.track.id != endId && acousticDistance(start, it) != null
        }.sortedBy { it.track.id }.toMutableList()
        val result = mutableListOf(start)
        val steps = minOf(count.coerceAtLeast(2) - 2, candidates.size)
        for (step in 1..steps) {
            val fraction = step.toDouble() / (steps + 1.0)
            val target = first.indices.map { first[it] + fraction * (last[it] - first[it]) }
            val next = candidates.minBy { distance(it.analysis!!.features, target) ?: Double.POSITIVE_INFINITY }
            result += next
            candidates.remove(next)
        }
        result += end
        return result
    }

    /**
     * Legacy artist centroid ranking. Artist IDs are preferred; artist names are used
     * when an ID is absent. Repeated recordings within an artist contribute once.
     */
    fun similarArtists(tracks: List<AnalyzedTrack>, artistId: String, count: Int): List<String> {
        if (count <= 0) return emptyList()
        val artists = tracks.filter { artistKey(it) != null && validAnalysis(it) }
            .groupBy { artistKey(it)!! }
        val referenceTracks = artists[artistId] ?: return emptyList()
        val referenceAnalysis = referenceTracks.first().analysis!!
        fun centroid(artistTracks: List<AnalyzedTrack>): List<Double>? {
            val compatible = artistTracks.filter {
                it.analysis!!.version == referenceAnalysis.version &&
                    it.analysis.features.size == referenceAnalysis.features.size
            }.distinctBy { it.analysis!!.audioHash.takeIf(String::isNotBlank) ?: it.track.id }
            if (compatible.isEmpty()) return null
            return referenceAnalysis.features.indices.map { index ->
                compatible.sumOf { it.analysis!!.features[index] / compatible.size }
            }
        }
        val reference = centroid(referenceTracks) ?: return emptyList()
        return artists.entries.filter { it.key != artistId }
            .mapNotNull { (id, members) -> centroid(members)?.let { distance(reference, it) }?.let { id to it } }
            .sortedWith(compareBy({ it.second }, { it.first }))
            .take(count)
            .map { it.first }
    }

    /**
     * Choose a different album by comparing the given seed with each resolved edition's
     * actual opener. When available, use closing/opening section analysis for the transition.
     * The selected edition is returned whole in disc/track order.
     *
     * The model has no release-group ID: pass only preferred available editions if several
     * editions of the same album exist.
     */
    fun guestDj(tracks: List<AnalyzedTrack>, seedId: String): List<AnalyzedTrack> {
        val seed = tracks.firstOrNull { it.track.id == seedId } ?: return emptyList()
        val seedAlbum = albumKey(seed) ?: return emptyList()
        return tracks.distinctBy { it.track.id }
            .filter { albumKey(it) != null && albumKey(it) != seedAlbum }
            .groupBy { albumKey(it)!! }
            .values.map { album ->
                album.sortedWith(compareBy({ it.track.disc }, { it.track.position }, { it.track.id }))
            }
            .mapNotNull { album ->
                val opener = album.first()
                val score = sectionDistance(seed, opener) ?: acousticDistance(seed, opener)
                score?.let { album to it }
            }
            .minWithOrNull(compareBy({ it.second }, { albumKey(it.first.first()) }))
            ?.first.orEmpty()
    }

    /**
     * Generate a station batch without repeating a catalog ID. A supplied seed is already
     * playing and is excluded from the batch; seedless radio chooses a concrete anchor,
     * preferring substantially heard context or favorites when available.
     *
     * Context is oldest to newest, and represents actual playback, not future queue entries.
     * Count is limited to 500 tracks per batch; nonpositive counts return no tracks.
     */
    fun radio(
        tracks: List<AnalyzedTrack>,
        seedId: String? = null,
        context: List<PlayedTrack> = emptyList(),
        count: Int = 25,
        random: Random = Random.Default,
    ): List<AnalyzedTrack> = startRadio(tracks, seedId, context, count, random).tracks

    /** Start a station and return a continuation state along with its first batch (at most 500 tracks). */
    fun startRadio(
        tracks: List<AnalyzedTrack>,
        seedId: String? = null,
        context: List<PlayedTrack> = emptyList(),
        count: Int = 25,
        random: Random = Random.Default,
    ): RadioBatch = radioBatch(tracks, seedId, context, count, random, RadioState(null, seedless = seedId == null))

    fun startTunedRadio(tracks: List<AnalyzedTrack>, seedId: String?, context: List<PlayedTrack>,
                        count: Int, variety: Int, artistGap: Int, random: Random): RadioBatch {
        return startPersonalRadio(tracks, seedId, context, count, variety, artistGap, emptyMap(), random)
    }

    fun startPersonalRadio(
        tracks: List<AnalyzedTrack>, seedId: String?, played: List<PlayedTrack>, count: Int,
        variety: Int, artistGap: Int, taste: Map<String, Double>, random: Random,
    ): RadioBatch {
        require(variety in 0..2 && artistGap in 0..8)
        return radioBatch(tracks, seedId, played, count, random,
            RadioState(null, variety = variety, artistGap = artistGap, seedless = seedId == null), taste)
    }

    /**
     * Continue a station. Supply only new playback observations since the preceding call,
     * in chronological order. Generated but unplayed tracks need not be included; they
     * help avoid repeats without contributing to listening guidance.
     * Count is limited to 500 tracks per batch; nonpositive counts return no tracks.
     */
    fun continueRadio(
        tracks: List<AnalyzedTrack>,
        state: RadioState,
        played: List<PlayedTrack> = emptyList(),
        count: Int = 25,
        random: Random = Random.Default,
    ): RadioBatch = radioBatch(tracks, null, played, count, random, state)

    fun continuePersonalRadio(
        tracks: List<AnalyzedTrack>, state: RadioState, played: List<PlayedTrack>, count: Int,
        taste: Map<String, Double>, random: Random,
    ): RadioBatch = radioBatch(tracks, null, played, count, random, state, taste)

    private const val PLAYED_HISTORY = 128
    private const val GENERATED_HISTORY = 512
    private const val MAX_RADIO_BATCH = 500
    private val genreSeparator = Regex("""[\s,;/&.+-]+""")

    private fun radioBatch(
        tracks: List<AnalyzedTrack>,
        seedId: String?,
        newPlays: List<PlayedTrack>,
        count: Int,
        random: Random,
        state: RadioState,
        taste: Map<String, Double> = emptyMap(),
    ): RadioBatch {
        val latestPlayedId = newPlays.lastOrNull { it.fraction.isFinite() && it.fraction >= 0.5 }?.id
        val validPlays = newPlays.asReversed().asSequence().filter { it.fraction.isFinite() && it.fraction > 0.0 }
            .take(PLAYED_HISTORY).map { if (it.fraction > 1.0) it.copy(fraction = 1.0) else it }.toList().asReversed()
        val played = (validPlays.asReversed().asSequence() + state.played.asReversed().asSequence())
            .filter { it.fraction.isFinite() && it.fraction > 0.0 }.take(PLAYED_HISTORY).toList().asReversed()
        val generatedIds = state.generatedIds.asReversed().asSequence().distinct().take(GENERATED_HISTORY).toList().asReversed()
        val retainedState = state.copy(
            played = played,
            generatedIds = generatedIds,
            lastPlayedId = if (state.anchor != null) latestPlayedId ?: state.lastPlayedId else null,
        )
        if (tracks.isEmpty()) return RadioBatch(emptyList(), retainedState)
        val catalog = tracks.filter { it.track.rating != 1 || it.track.id == seedId }.distinctBy { it.track.id }
        if (catalog.isEmpty()) return RadioBatch(emptyList(), retainedState)
        val byId = catalog.associateBy { it.track.id }
        val explicitSeed = seedId?.let { byId[it] ?: return RadioBatch(emptyList(), retainedState) }
        val storedAnchor = state.anchor?.let {
            if (validAnalysis(it)) it else byId[it.track.id]?.takeIf(::validAnalysis) ?: it
        }
        if (count <= 0) return RadioBatch(emptyList(), retainedState.copy(anchor = storedAnchor ?: explicitSeed))
        val heard = played.mapNotNull { play ->
            val track = byId[play.id] ?: return@mapNotNull null
            Observation(track, play.fraction.coerceAtMost(1.0))
        }
        val substantiallyHeard = heard.filter { it.fraction >= 0.5 }
        val heardIds = played.map { it.id }.toSet()
        val anchor = storedAnchor ?: explicitSeed ?: substantiallyHeard.lastOrNull()?.track
            ?: chooseAnchor(catalog.filter { it.track.id !in heardIds }.ifEmpty { catalog }, random, taste)
        val startsWithAnchor = state.anchor == null && explicitSeed == null && substantiallyHeard.isEmpty()
        val lastPlayedId = if (state.anchor == null) {
            latestPlayedId?.takeIf { it == anchor.track.id }
        } else retainedState.lastPlayedId
        val previousTrack = if (lastPlayedId == anchor.track.id) anchor else byId[lastPlayedId] ?: anchor
        val result = mutableListOf<AnalyzedTrack>()
        // The seed is already playing on the first call. On continuation it may eventually
        // play again, once fresh alternatives are exhausted (including a one-track library).
        val batchSize = count.coerceAtMost(MAX_RADIO_BATCH)
        val generatedSet = (generatedIds + anchor.track.id).toSet()
        // A shared "psychedelic" credit is more informative than "pop" in a pop-heavy
        // catalog. Learn that distinction from the listener's library rather than a genre list.
        val genres = catalog.mapNotNull { it.genre }.distinct().associateWith {
            it.lowercase().split(genreSeparator).filter(String::isNotBlank).toSet()
        }
        val seedGenres = genres[anchor.genre].orEmpty()
        val frequency = seedGenres.associateWith { token -> catalog.count { token in genres[it.genre].orEmpty() } }
        val weights = frequency.mapValues { (_, n) -> 1.0 / sqrt(n.coerceAtLeast(1).toDouble()) }
        val totalWeight = weights.values.sum()
        val genreWeight = listOf(.24, .16, .08)[state.variety]
        val observations = substantiallyHeard.filter { it.track.track.id != anchor.track.id }.takeLast(5)
        val guidance = contextualGuidance(anchor, observations, appendAnchor = state.anchor == null)
        val personal = taste.isNotEmpty() && catalog.any { taste.score(it) != 0.0 }
        val feedback = if (personal && state.anchor != null && validPlays.isNotEmpty()) {
            sessionFeedback(anchor, played, byId)
        } else null
        // An explicit seed is the user's current choice. Recent coherent listening or
        // a fresh skip/replay further reduces how much their lifetime profile can steer it.
        val tasteWeight = (if (state.seedless) .18 else .065) *
            (1.0 - .8 * (if (feedback != null) 1.0 else guidance?.strength ?: 0.0))
        val anchorScores = catalog.associate { candidate ->
            val overlap = when {
                seedGenres.isEmpty() || candidate.genre.isNullOrBlank() -> 0.0
                anchor.genre.equals(candidate.genre, ignoreCase = true) -> 1.0
                else -> genres[candidate.genre].orEmpty().sumOf { weights[it] ?: 0.0 } / totalWeight * .9
            }
            val score = rankingDistance(anchor, candidate) - genreWeight * overlap -
                (if (sameArtist(anchor, candidate)) .035 else 0.0)
            candidate.track.id to if (personal) score - tasteWeight * taste.score(candidate) else score
        }
        // Rank the library against the seed once. Spend the more expensive transition and
        // listening-history comparisons on a neighbourhood sized for the requested variety.
        val neighborhood = maxOf(64, batchSize * listOf(4, 12, 32)[state.variety])
        val exploration = listOf(0.003, 0.015, 0.09)[state.variety]
        val remaining = catalog.asSequence()
            .filter { it.track.rating != 1 && (state.anchor != null || it.track.id != anchor.track.id) }
            .sortedWith(compareBy({ it.track.id in generatedSet }, { it.track.id in heardIds }, { anchorScores[it.track.id] }))
            .take(neighborhood).toMutableList()
        if (startsWithAnchor) result += anchor
        val recent = (heard.takeLast(8).map { it.track } + generatedIds.takeLast(8).mapNotNull { byId[it] })
            .asReversed().distinctBy { it.track.id }.take(8).asReversed().toMutableList()
        if (recent.isEmpty() || state.anchor == null && recent.last().track.id != previousTrack.track.id) recent += previousTrack
        val generatedPositions = generatedIds.withIndex().associate { it.value to it.index }
        val guidanceAge = if (latestPlayedId == null && feedback == null) generatedIds.size else 0
        var previous = previousTrack
        var generated = 0
        while (result.size < batchSize && remaining.isNotEmpty()) {
            val ungenerated = remaining.filter { it.track.id !in generatedSet }
            val pool = ungenerated.filter { it.track.id !in heardIds }
                .ifEmpty { ungenerated.ifEmpty { remaining } }
            val decay = 1.0 / (1.0 + (guidanceAge + generated) * 0.65)
            val spaced = if (state.artistGap == 0) pool else {
                val lastArtists = recent.takeLast(state.artistGap).mapNotNull(::artistKey).toSet()
                pool.filter { artistKey(it) !in lastArtists }.ifEmpty { pool }
            }
            val next = spaced.minBy { candidate ->
                val anchorScore = anchorScores.getValue(candidate.track.id)
                val transition = transitionDistance(previous, candidate)
                val contextScore = guidance?.distanceTo(candidate) ?: anchorScore
                val contextWeight = (guidance?.strength ?: 0.0) * 0.32 * decay
                val energyPenalty = guidance?.energyTarget?.let { target ->
                    energy(candidate)?.let { abs(it - target) * 0.08 * guidance.strength * decay } ?: 0.0
                } ?: 0.0
                val repeatPenalty = generatedPositions[candidate.track.id]?.let {
                    0.20 * (it + 1.0) / generatedIds.size
                } ?: 0.0
                (0.76 - contextWeight) * anchorScore + 0.24 * transition +
                    contextWeight * contextScore + energyPenalty + (feedback?.penalty(candidate) ?: 0.0) * decay +
                    repetitionPenalty(candidate, recent) + repeatPenalty - preference(candidate) * 0.035 +
                    random.nextDouble() * exploration
            }
            result += next
            remaining.remove(next)
            recent += next
            if (recent.size > 8) recent.removeAt(0)
            previous = next
            generated++
        }
        val nextGeneratedIds = (generatedIds + result.map { it.track.id })
            .asReversed().distinct().take(GENERATED_HISTORY).asReversed().toList()
        return RadioBatch(result, retainedState.copy(anchor = anchor, generatedIds = nextGeneratedIds, lastPlayedId = lastPlayedId))
    }

    /**
     * Reorder queue entries after currentIndex. The played prefix and current entry stay
     * in place, and every upcoming occurrence (including intentional duplicates) is retained.
     * A currentIndex of -1 means the entire queue is awaiting playback.
     * Large queues sample a bounded candidate set at each step to keep sequencing practical
     * on a CPU-only server; small queues examine every remaining entry.
     */
    fun smartShuffle(
        queue: List<AnalyzedTrack>,
        currentIndex: Int = -1,
        random: Random = Random.Default,
    ): List<AnalyzedTrack> {
        val prefixSize = currentIndex.coerceIn(-1, queue.lastIndex) + 1
        val result = queue.take(prefixSize).toMutableList()
        val remaining = queue.drop(prefixSize).toMutableList()
        if (result.isEmpty() && remaining.isNotEmpty()) {
            result += remaining.removeAt(random.nextInt(remaining.size))
        }
        while (remaining.isNotEmpty()) {
            val previous = result.last()
            val recent = result.takeLast(8)
            val candidates =
                if (remaining.size <= 64) remaining.indices.toList()
                else List(64) { random.nextInt(remaining.size) }
            val nextIndex = candidates.minBy { index ->
                val candidate = remaining[index]
                transitionDistance(previous, candidate) + repetitionPenalty(candidate, recent) * 1.5 +
                    random.nextDouble() * 0.08
            }
            // The remaining order is irrelevant. Swap with the last entry rather than
            // shifting an entire library's worth of queue entries for every removal.
            val next = remaining[nextIndex]
            val last = remaining.removeAt(remaining.lastIndex)
            if (nextIndex < remaining.size) remaining[nextIndex] = last
            result += next
        }
        return result
    }

    private fun acousticDistance(first: AnalyzedTrack, second: AnalyzedTrack): Double? {
        val a = first.analysis ?: return null
        val b = second.analysis ?: return null
        if (a.version != b.version) return null
        return distance(a.features, b.features)
    }

    private fun validAnalysis(track: AnalyzedTrack): Boolean =
        track.analysis?.features?.let { it.isNotEmpty() && it.all(Double::isFinite) } == true

    private fun sectionDistance(first: AnalyzedTrack, second: AnalyzedTrack): Double? {
        val a = first.analysis ?: return null
        val b = second.analysis ?: return null
        if (a.version != b.version) return null
        return distance(a.closing, b.opening)
    }

    internal fun artistKey(track: AnalyzedTrack): String? =
        track.track.artistId?.takeIf(String::isNotBlank) ?: track.track.artist.takeIf(String::isNotBlank)

    private fun albumKey(track: AnalyzedTrack): String? =
        track.track.albumId?.takeIf(String::isNotBlank)
            ?: track.track.album.takeIf(String::isNotBlank)?.let { "${track.track.artist}\u0000$it" }

    private fun sameArtist(first: AnalyzedTrack, second: AnalyzedTrack): Boolean =
        artistKey(first)?.let { it == artistKey(second) } == true

    private fun sameAlbum(first: AnalyzedTrack, second: AnalyzedTrack): Boolean =
        albumKey(first)?.let { it == albumKey(second) } == true

    private fun normalized(distance: Double): Double = distance / (1.0 + distance)

    private fun rankingDistance(first: AnalyzedTrack, second: AnalyzedTrack): Double =
        acousticDistance(first, second)?.let(::normalized) ?: when {
            sameAlbum(first, second) -> 0.32
            sameArtist(first, second) -> 0.43
            else -> 0.67
        }

    private fun transitionDistance(first: AnalyzedTrack, second: AnalyzedTrack): Double =
        sectionDistance(first, second)?.let(::normalized) ?: rankingDistance(first, second)

    private fun preference(track: AnalyzedTrack): Double =
        if (track.track.starred) 1.0 else
            ((track.track.rating?.takeUnless { it == 0 } ?: 3).coerceIn(1, 5) - 3) / 2.0

    private fun Map<String, Double>.score(track: AnalyzedTrack): Double =
        get(track.track.id)?.takeIf(Double::isFinite)?.coerceIn(-1.0, 1.0) ?: 0.0

    private fun chooseAnchor(catalog: List<AnalyzedTrack>, random: Random, taste: Map<String, Double>): AnalyzedTrack {
        if (taste.isNotEmpty() && catalog.any { taste.score(it) != 0.0 }) {
            // Mix a draw across the playable library with one across positive evidence.
            // Even a small known region can surface in a large catalog. Strong evidence
            // gets up to 3/4 of the probability mass; the rest allows discovery.
            fun base(track: AnalyzedTrack) =
                (1.0 + preference(track)) * (1.0 + .8 * taste.score(track).coerceAtMost(0.0))
            val baseMass = catalog.sumOf(::base)
            val positiveMass = catalog.sumOf { taste.score(it).coerceAtLeast(0.0) }
            val strongest = catalog.maxOf { taste.score(it).coerceAtLeast(0.0) }
            val guidedMass = baseMass * 3.0 * strongest
            var draw = random.nextDouble(baseMass + guidedMass)
            for (track in catalog) {
                draw -= base(track)
                if (positiveMass > 0.0) draw -= guidedMass * (taste.score(track).coerceAtLeast(0.0) / positiveMass)
                if (draw < 0.0) return track
            }
            return catalog.last()
        }
        val favorites = catalog.filter { preference(it) > 0.0 }
        val pool = favorites.ifEmpty {
            catalog.filter { validAnalysis(it) && preference(it) >= 0.0 }
                .ifEmpty { catalog.filter { preference(it) >= 0.0 }.ifEmpty { catalog } }
        }
        val weight = pool.sumOf { 1.0 + preference(it) }
        if (weight <= 0.0) return pool.random(random)
        var draw = random.nextDouble(weight)
        for (candidate in pool) {
            draw -= 1.0 + preference(candidate)
            if (draw < 0.0) return candidate
        }
        return pool.last()
    }

    private fun repetitionPenalty(candidate: AnalyzedTrack, recent: List<AnalyzedTrack>): Double {
        var penalty = 0.0
        for ((offset, previous) in recent.asReversed().withIndex()) {
            val age = 1.0 / (offset + 1.0)
            val hash = candidate.analysis?.audioHash
            val sameRecording = !hash.isNullOrBlank() && hash == previous.analysis?.audioHash
            penalty += when {
                candidate.track.id == previous.track.id || sameRecording -> 0.45 * age
                sameArtist(candidate, previous) -> 0.10 * age
                sameAlbum(candidate, previous) -> 0.07 * age
                else -> 0.0
            }
        }
        return penalty
    }

    private data class Observation(val track: AnalyzedTrack, val fraction: Double)

    private data class SessionFeedback(val track: AnalyzedTrack, val weight: Double) {
        fun penalty(candidate: AnalyzedTrack): Double {
            val distance = acousticDistance(track, candidate) ?: return 0.0
            return weight * (1.0 - distance / .30).coerceAtLeast(0.0)
        }
    }

    private fun sessionFeedback(
        anchor: AnalyzedTrack, played: List<PlayedTrack>, byId: Map<String, AnalyzedTrack>,
    ): SessionFeedback? {
        val last = played.last()
        val track = byId[last.id] ?: return null
        val distance = acousticDistance(anchor, track) ?: return null
        if (distance >= .85) return null
        // A short nonzero play means "not now". Only repeated substantial listening
        // supplies the opposite signal. Neither changes the listener's long-term taste.
        val weight = when {
            last.fraction < .20 -> .10 * (1.0 - last.fraction / .20)
            last.fraction >= .85 && played.takeLast(8).dropLast(1).any { it.id == last.id && it.fraction >= .85 } -> -.10
            else -> return null
        }
        return SessionFeedback(track, weight)
    }

    private data class Guidance(
        val observations: List<Pair<AnalyzedTrack, Double>>,
        val strength: Double,
        val energyTarget: Double?,
    ) {
        fun distanceTo(candidate: AnalyzedTrack): Double =
            observations.sumOf { (track, weight) -> rankingDistance(track, candidate) * weight } /
                observations.sumOf { it.second }
    }

    private fun contextualGuidance(
        anchor: AnalyzedTrack,
        observations: List<Observation>,
        appendAnchor: Boolean,
    ): Guidance? {
        if (observations.isEmpty()) return null
        // A deliberate jump to a very different seed cancels the preceding run.
        val lastDistance = acousticDistance(anchor, observations.last().track) ?: return null
        if (lastDistance >= 0.85) return null
        val near = observations.mapIndexedNotNull { index, observation ->
            val d = acousticDistance(anchor, observation.track) ?: return@mapIndexedNotNull null
            if (d >= 0.85) return@mapIndexedNotNull null
            val recency = (index + 1.0) / observations.size
            observation.track to observation.fraction * recency * (1.0 - d / 0.85)
        }
        if (near.isEmpty()) return null
        val agreement = near.sumOf { it.second } /
            observations.indices.sumOf { (it + 1.0) / observations.size }
        val strength = (agreement * 1.5).coerceIn(0.0, 1.0)
        // On later batches the original anchor is historical, not the newest observation.
        val ordered = near.map { it.first }.let { if (appendAnchor) it + anchor else it }
        val trend = if (near.size == observations.size) energyTrend(ordered) else null
        return Guidance(near, strength, trend)
    }

    /** Only the known legacy energy coordinate is eligible for directional extrapolation. */
    private fun energy(track: AnalyzedTrack): Double? =
        track.analysis?.takeIf { it.version == ANALYSIS_VERSION && it.features.size == 6 }
            ?.features?.last()?.takeIf { it.isFinite() && it in 0.0..1.0 }

    private fun energyTrend(tracks: List<AnalyzedTrack>): Double? {
        if (tracks.size < 3) return null
        val values = tracks.map { energy(it) ?: return null }
        val changes = values.zipWithNext { a, b -> b - a }
        val slope = changes.average()
        if (abs(slope) < 0.015 || changes.any { it * slope < 0.0 }) return null
        return (values.last() + slope.coerceIn(-0.12, 0.12)).coerceIn(0.0, 1.0)
    }
}
