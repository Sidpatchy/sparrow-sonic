package com.sidpatchy.sparrow.sonic

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecommendationsTest {
    @Test
    fun legacyDistanceAndSimilarityRejectUnusableVectors() {
        assertEquals(0.5, Recommendations.distance(listOf(0.0, 0.0), listOf(0.3, 0.4)))
        assertEquals(0.75, Recommendations.similarity(listOf(0.0, 0.0), listOf(0.3, 0.4)))
        assertEquals(0.0, Recommendations.similarity(listOf(0.0), listOf(3.0)))
        assertNull(Recommendations.distance(emptyList(), emptyList()))
        assertNull(Recommendations.distance(listOf(0.0), listOf(0.0, 0.0)))
        assertNull(Recommendations.distance(listOf(Double.NaN), listOf(0.0)))
        assertNull(Recommendations.distance(listOf(Double.POSITIVE_INFINITY), listOf(0.0)))
    }

    @Test
    fun similarTracksAndPathMatchLegacyRanking() {
        val start = track("start", 0.0)
        val first = track("first", 0.3)
        val second = track("second", 0.7)
        val end = track("end", 1.0)
        val invalid = track("invalid", Double.NaN)
        val otherVersion = track("other-version", 0.1, version = ANALYSIS_VERSION + 1)
        val tracks = listOf(end, second, invalid, otherVersion, start, first, track("unknown"))
        assertEquals(listOf(first, second, end), Recommendations.similar(tracks, "start", 10))
        assertEquals(listOf(start, first, second, end), Recommendations.path(tracks, "start", "end", 4))
        assertEquals(listOf(start, end), Recommendations.path(tracks, "start", "end", 2))
        assertEquals(listOf(start), Recommendations.path(tracks, "start", "start", 8))
        assertTrue(Recommendations.path(tracks, "start", "other-version", 4).isEmpty())
        assertTrue(Recommendations.similar(tracks, "unknown", 5).isEmpty())
    }

    @Test
    fun artistCentroidsCountIdenticalRecordingsOnce() {
        val tracks = listOf(
            track("seed", 0.0, artist = "seed-artist"),
            track("near1", 0.2, artist = "near", hash = "audio"),
            track("near2", 0.2, artist = "near", hash = "audio"),
            track("near3", 0.8, artist = "near"),
            track("closer", 0.45, artist = "closer"),
            track("unanalysed", artist = "missing"),
        )
        assertEquals(listOf("closer", "near"), Recommendations.similarArtists(tracks, "seed-artist", 5))
    }

    @Test
    fun guestDjUsesActualOpenerAndRetainsEntireAlbumInOrder() {
        val seed = track("seed", 0.0, album = "current")
        val currentOpener = track("current-opener", 0.0, album = "current", position = 1)
        val best = track("best", 0.1, album = "best-album", position = 1)
        val bestUnanalysed = track("best-unanalysed", album = "best-album", position = 2)
        val bestDiscTwo = track("best-disc-two", 0.8, album = "best-album", disc = 2, position = 1)
        val other = track("other", 0.4, album = "other-album", position = 1)
        val missingOpener = track("missing", album = "missing-opener", position = 1)
        val goodSecond = track("good-second", 0.01, album = "missing-opener", position = 2)
        val tracks = listOf(bestDiscTwo, currentOpener, bestUnanalysed, other, best, seed, goodSecond, missingOpener)
        assertEquals(listOf(best, bestUnanalysed, bestDiscTwo), Recommendations.guestDj(tracks, "seed"))
    }

    @Test
    fun guestDjUsesSectionTransitionsWhenPresent() {
        val seed = track("seed", 0.1, album = "seed", closing = listOf(0.9))
        val closeWhole = track("near", 0.1, album = "near", opening = listOf(0.1))
        val closeSection = track("smooth", 0.8, album = "smooth", opening = listOf(0.85))
        assertEquals(listOf(closeSection), Recommendations.guestDj(listOf(seed, closeWhole, closeSection), "seed"))
    }

    @Test
    fun sameSeedFollowsDifferentSubstantiallyHeardContext() {
        val seed = track("seed", 0.5)
        val leftFirst = track("left-first", 0.2)
        val leftLast = track("left-last", 0.25)
        val rightFirst = track("right-first", 0.8)
        val rightLast = track("right-last", 0.75)
        val left = track("left", 0.4)
        val right = track("right", 0.6)
        val tracks = listOf(seed, leftFirst, rightFirst, leftLast, rightLast, left, right)
        assertEquals(
            listOf(left),
            Recommendations.radio(tracks, "seed", listOf(PlayedTrack("left-first"), PlayedTrack("left-last")), 1, Random(0)),
        )
        assertEquals(
            listOf(right),
            Recommendations.radio(tracks, "seed", listOf(PlayedTrack("right-first"), PlayedTrack("right-last")), 1, Random(0)),
        )
    }

    @Test
    fun explicitSeedOverridesPreviousRunAndUnheardEntries() {
        val seed = track("seed", 0.0)
        val past = track("past", 1.0)
        val close = track("close", 0.05)
        val distant = track("distant", 0.9)
        val tracks = listOf(seed, past, close, distant)
        val context = listOf(PlayedTrack("past"), PlayedTrack("close", 0.0), PlayedTrack("seed"))
        assertEquals(listOf(close), Recommendations.radio(tracks, "seed", context, 1, Random(0)))
    }

    @Test
    fun radioStartsInOneFavoriteRegionAndStaysAnchored() {
        val anchor = track("favorite", 0.0, starred = true)
        val neighbors = List(5) { index -> track("neighbor-$index", 0.05 * (index + 1)) }
        val elsewhere = List(5) { index -> track("elsewhere-$index", 0.8 + 0.02 * index) }
        val batch = Recommendations.radio(elsewhere + neighbors + anchor, count = 6, random = Random(5))
        assertEquals(anchor, batch.first())
        assertEquals(neighbors.toSet(), batch.drop(1).toSet())
    }

    @Test
    fun radioSupportsSparseCatalogAndExhaustsItWithoutRepeatingIds() {
        val seed = track("seed", artist = "artist")
        val related = track("related", artist = "artist")
        val missing = track("missing")
        val invalid = track("invalid", Double.NaN)
        val catalog = listOf(seed, related, missing, invalid, related)
        val batch = Recommendations.radio(catalog, "seed", count = 20, random = Random(0))
        assertEquals(related, batch.first())
        assertEquals(setOf(related, missing, invalid), batch.toSet())
        assertEquals(3, batch.size)
        assertEquals(4, Recommendations.radio(catalog, count = 20, random = Random(0)).size)
        assertTrue(Recommendations.radio(catalog, "missing-id").isEmpty())
    }

    @Test
    fun radioContinuationAvoidsHeardTracksUntilFreshTracksAreExhausted() {
        val seed = track("seed", 0.0)
        val heard = track("heard", 0.01)
        val fresh = track("fresh", 0.15)
        val catalog = listOf(seed, heard, fresh)
        val context = listOf(PlayedTrack("heard"), PlayedTrack("seed"))
        val batch = Recommendations.radio(catalog, context = context, count = 8, random = Random(0))
        assertEquals(listOf(fresh, heard), batch)
    }

    @Test
    fun stationContinuationKeepsAnchorAndSeparatesGeneratedFromPlayed() {
        val seed = track("seed", 0.0)
        val tracks = listOf(seed) + List(8) { index -> track("track-$index", (index + 1) * 0.05) }
        val first = Recommendations.startRadio(tracks, "seed", count = 2, random = Random(0))
        assertEquals(seed, first.state.anchor)
        assertEquals(first.tracks.map { it.track.id }, first.state.generatedIds)
        assertTrue(first.state.played.isEmpty())
        assertNull(first.state.lastPlayedId)

        val played = PlayedTrack(first.tracks.first().track.id, 0.9)
        val second = Recommendations.continueRadio(tracks, first.state, listOf(played), count = 2, random = Random(0))
        assertEquals(seed, second.state.anchor)
        assertEquals(listOf(played), second.state.played)
        assertEquals(played.id, second.state.lastPlayedId)
        assertTrue(second.tracks.none { it in first.tracks || it == seed })
        assertEquals((first.tracks + second.tracks).map { it.track.id }, second.state.generatedIds)
        assertTrue(first.state.played.isEmpty())
    }

    @Test
    fun tunedRadioUsesGenreAvoidsDislikesAndRetainsArtistSpacingAcrossBatches() {
        val seed = track("seed", .5).copy(genre = "Psychedelic Pop")
        val a = track("a", .51, artist = "A").copy(genre = "Psychedelic Pop")
        val alternate = track("alternate", .55, artist = "A").copy(genre = "Psychedelic Pop")
        val pop = track("pop", .5).copy(genre = "Power Pop")
        val other = track("other", .5).copy(genre = "Soundtrack")
        val dislike = a.copy(track = a.track.copy(id = "disliked", rating = 1))
        val catalog = listOf(seed, a, alternate, pop, other, dislike)
        val first = Recommendations.startTunedRadio(catalog, "seed", emptyList(), 1, 0, 2, Random(42))
        assertEquals(listOf(a), first.tracks)
        val next = Recommendations.continueRadio(catalog, first.state, count = 4, random = Random(42))
        assertEquals(pop, next.tracks.first())
        assertFalse(dislike in next.tracks)
        assertTrue(next.tracks.indexOf(alternate) >= 2)
    }

    @Test
    fun stationHistoryIsBoundedAndAnchorSurvivesCatalogChanges() {
        val seed = track("seed", 0.0, starred = true)
        val tracks = listOf(seed) + List(150) { index -> track("track-$index", index / 150.0) }
        val first = Recommendations.startRadio(tracks, count = 151, random = Random(0))
        assertEquals(seed, first.state.anchor)
        assertEquals(151, first.tracks.size)
        assertEquals(151, first.state.generatedIds.size)
        val played = first.tracks.map { PlayedTrack(it.track.id) }
        val second = Recommendations.continueRadio(tracks.drop(1), first.state, played, count = 200, random = Random(1))
        assertEquals(seed, second.state.anchor)
        assertEquals(128, second.state.played.size)
        assertEquals(151, second.state.generatedIds.size)
        assertEquals(150, second.tracks.distinctBy { it.track.id }.size)
        assertEquals(150, second.tracks.size)
    }

    @Test
    fun largeConsecutiveBatchesAreCappedAndDoNotRepeatWhenFreshTracksRemain() {
        val seed = track("seed", 0.0)
        val catalog = listOf(seed) + List(1000) { index -> track("track-$index", index / 1000.0) }
        val first = Recommendations.startRadio(catalog, "seed", count = 1000, random = Random(0))
        val second = Recommendations.continueRadio(catalog, first.state, count = 1000, random = Random(1))
        assertEquals(500, first.tracks.size)
        assertEquals(500, second.tracks.size)
        val firstIds = first.tracks.map { it.track.id }.toSet()
        val secondIds = second.tracks.map { it.track.id }.toSet()
        assertEquals(500, firstIds.size)
        assertEquals(500, secondIds.size)
        assertTrue(firstIds.intersect(secondIds).isEmpty())
        assertTrue(seed.track.id !in secondIds)
        assertEquals(500, first.state.generatedIds.size)
        assertEquals(512, second.state.generatedIds.size)
        assertEquals((first.tracks + second.tracks).takeLast(512).map { it.track.id }, second.state.generatedIds)
        assertTrue(second.state.played.isEmpty())
    }

    @Test
    fun stationHydratesAnAnchorWhenItsAnalysisBecomesUsable() {
        val hydrated = track("seed", 0.0)
        val unavailable = listOf(
            track("seed"),
            track("seed", Double.NaN),
            hydrated.copy(analysis = hydrated.analysis!!.copy(features = emptyList())),
        )
        val near = track("near", 0.05)
        val far = track("far", 0.95)
        for (seed in unavailable) {
            val first = Recommendations.startRadio(listOf(seed), "seed", count = 0)
            val second = Recommendations.continueRadio(
                listOf(hydrated, far, near), first.state, count = 1, random = Random(0),
            )
            assertEquals(hydrated, second.state.anchor)
            assertEquals(listOf(near), second.tracks)
        }
    }

    @Test
    fun validStationAnchorRemainsFixedWhenCatalogTrackChangesOrDisappears() {
        val original = track("seed", 0.0)
        val changed = track("seed", 1.0)
        val near = track("near", 0.05)
        val far = track("far", 0.95)
        val first = Recommendations.startRadio(listOf(original), "seed", count = 0)
        for (catalog in listOf(listOf(changed, near, far), listOf(near, far))) {
            val next = Recommendations.continueRadio(catalog, first.state, count = 1, random = Random(0))
            assertEquals(original, next.state.anchor)
            assertEquals(listOf(near), next.tracks)
        }
    }

    @Test
    fun zeroRatingHasTheSameNeutralInfluenceAsMissingRating() {
        val seed = track("seed", 0.5)
        val unrated = track("unrated", 0.5)
        val zeroRated = unrated.copy(track = unrated.track.copy(rating = 0))
        val missingRating = listOf(seed, unrated)
        val zeroRating = listOf(seed, zeroRated)
        for (randomSeed in 0..10) {
            val expected = Recommendations.radio(missingRating, count = 1, random = Random(randomSeed))
            val actual = Recommendations.radio(zeroRating, count = 1, random = Random(randomSeed))
            assertEquals(expected.map { it.track.id }, actual.map { it.track.id })
            val other = track("other", 0.5)
            val expectedNext = Recommendations.radio(missingRating + other, "seed", count = 1, random = Random(randomSeed))
            val actualNext = Recommendations.radio(zeroRating + other, "seed", count = 1, random = Random(randomSeed))
            assertEquals(expectedNext.map { it.track.id }, actualNext.map { it.track.id })
        }
    }

    @Test
    fun aSingleTrackStationCanContinueAfterExhaustion() {
        val only = track("only", 0.2)
        val first = Recommendations.startRadio(listOf(only), count = 10, random = Random(0))
        assertEquals(listOf(only), first.tracks)
        val second = Recommendations.continueRadio(
            listOf(only), first.state, listOf(PlayedTrack("only")), count = 10, random = Random(0),
        )
        assertEquals(listOf(only), second.tracks)
    }

    @Test
    fun tasteProjectsSeparateLocalRegionsAndLeavesUnrelatedTracksNeutral() {
        val catalog = listOf(
            track("low", .0), track("high", 1.0), track("low neighbor", .03),
            track("high neighbor", .97), track("midpoint", .5),
            track("disliked").copy(genre = "Jazz"), track("related").copy(genre = "jazz"),
            track("unrated genre").copy(genre = "Soul"), track("incompatible", 0.0, version = 2),
            track("missing"), track("invalid", Double.NaN),
        )
        val likes = listOf(TrackTaste("low", 1.0, 1.0), TrackTaste("high", 1.0, 1.0))
        val scores = TasteLearning.scores(catalog, likes + TrackTaste("disliked", -1.0, 1.0))
        assertEquals(1.0, scores["low"])
        assertTrue(scores.getValue("low neighbor") > 0)
        assertTrue(scores.getValue("high neighbor") > 0)
        assertTrue(scores.getValue("related") < 0)
        for (id in listOf("midpoint", "unrated genre", "incompatible", "missing", "invalid")) {
            assertEquals(0.0, scores[id] ?: 0.0)
        }
        val weak = TasteLearning.scores(catalog, listOf(TrackTaste("low", 1.0, .05)))
        assertTrue(weak.getValue("low") < scores.getValue("low"))
        assertTrue(weak.getValue("low neighbor") < scores.getValue("low neighbor"))
        assertEquals(0.0, weak["high neighbor"] ?: 0.0)
        val opposite = TasteLearning.scores(catalog, likes.map { it.copy(evidence = -it.evidence) })
        assertEquals(-scores.getValue("low neighbor"), opposite["low neighbor"])
        assertTrue(TasteLearning.scores(catalog, emptyList()).isEmpty())
    }

    @Test
    fun invalidEvidenceAndMissingIdsCannotLeakIntoOtherScores() {
        val catalog = listOf(track("one"), track("two"), track("three"))
        val scores = TasteLearning.scores(catalog, listOf(
            TrackTaste("outside", 1.0, 1.0), TrackTaste("one", 20.0, 5.0),
            TrackTaste("one", Double.NaN, 1.0), TrackTaste("two", 1.0, Double.POSITIVE_INFINITY),
            TrackTaste("three", 1.0, -1.0),
        ))
        assertEquals(mapOf("one" to 1.0), scores)
    }

    @Test
    fun emptyOrUnmatchedTasteReproducesLegacyBatchesIncludingContinuation() {
        val catalog = List(9) { track("$it", it / 9.0, starred = it == 5) }
        for (seed in listOf(null, "4")) {
            val legacy = Recommendations.startTunedRadio(catalog, seed, emptyList(), 3, 2, 1, Random(4))
            val played = listOf(PlayedTrack(legacy.tracks.first().track.id, .08))
            val continued = Recommendations.continueRadio(catalog, legacy.state, played, 3, Random(5))
            for (taste in listOf(emptyMap(), mapOf("unknown" to .9, "1" to Double.NaN))) {
                val first = Recommendations.startPersonalRadio(catalog, seed, emptyList(), 3, 2, 1, taste, Random(4))
                assertEquals(legacy, first)
                assertEquals(continued, Recommendations.continuePersonalRadio(catalog, first.state, played, 3, taste, Random(5)))
            }
        }
    }

    @Test
    fun distinctPersonalProfilesBreakTiesButCannotDisplaceAnExplicitSeed() {
        val catalog = listOf(track("seed", .5), track("a", .48), track("b", .52), track("far", 1.0))
        for ((liked, disliked) in listOf("a" to "b", "b" to "a")) {
            val taste = mapOf(liked to .8, disliked to -.8, "far" to 100.0)
            val first = Recommendations.startPersonalRadio(catalog, "seed", emptyList(), 1, 0, 0, taste, Random(2))
            assertEquals(liked, first.tracks.single().track.id)
            val second = Recommendations.continuePersonalRadio(catalog, first.state, emptyList(), 1, taste, Random(2))
            assertEquals(disliked, second.tracks.single().track.id)
        }
    }

    @Test
    fun seedlessCanStartInEitherKnownRegionAndStillDiscoverUnratedMusic() {
        val catalog = listOf(track("low", .0), track("high", 1.0)) + List(80) { track("$it", .5) }
        val taste = mapOf("low" to 1.0, "high" to 1.0)
        val anchors = (0 until 100).map { seed ->
            Recommendations.startPersonalRadio(catalog, null, emptyList(), 1, 0, 0, taste, Random(seed))
                .tracks.single().track.id
        }
        assertTrue(anchors.count { it == "low" } > 15)
        assertTrue(anchors.count { it == "high" } > 15)
        assertTrue(anchors.count { it !in taste } in 5..45)
    }

    @Test
    fun seedlessContinuationGivesTasteMoreRoomThanTheSameExplicitSeed() {
        val seed = track("seed", .5)
        val catalog = listOf(seed, track("close", .5), track("preferred", .6))
        val taste = mapOf("preferred" to 1.0)
        fun next(seedId: String?): String {
            val first = Recommendations.startPersonalRadio(
                listOf(seed), seedId, emptyList(), 1, 0, 0, taste, Random(0),
            )
            return Recommendations.continuePersonalRadio(catalog, first.state, emptyList(), 1, taste, Random(0))
                .tracks.single().track.id
        }
        assertEquals("close", next("seed"))
        assertEquals("preferred", next(null))
    }

    @Test
    fun tasteCanBringAPlausibleMatchIntoTheShortlist() {
        val seed = track("seed", .5)
        val catalog = listOf(seed) + List(100) { track("$it", .5) } + track("preferred", .51)
        val first = Recommendations.startPersonalRadio(
            catalog, "seed", emptyList(), 1, 0, 0, mapOf("preferred" to 1.0), Random(0),
        )
        assertEquals("preferred", first.tracks.single().track.id)
    }

    @Test
    fun freshSkipCanOutweighLifetimeTasteWithoutTreatingUnplayedEntriesAsSkips() {
        val seed = track("seed", .5)
        val catalog = listOf(seed, track("heard", .4), track("left", .4), track("right", .6))
        val state = RadioState(seed, generatedIds = listOf("heard"), variety = 0)
        val taste = mapOf("left" to 1.0, "right" to -1.0)
        fun next(played: List<PlayedTrack>) = Recommendations.continuePersonalRadio(
            catalog, state, played, 1, taste, Random(0),
        ).tracks.single().track.id
        assertEquals("left", next(emptyList()))
        assertEquals("left", next(listOf(PlayedTrack("heard", 0.0))))
        assertEquals("right", next(listOf(PlayedTrack("heard", .05))))
        assertEquals("left", next(listOf(PlayedTrack("heard", .35))))
    }

    @Test
    fun recentSubstantialReplayAddsMoreLocalGuidanceThanOneCompletion() {
        val seed = track("anchor", 0.0)
        val catalog = listOf(seed, track("heard", .65, closing = listOf(.5)),
            track("near seed", .61, opening = listOf(.5)), track("like replay", .65, opening = listOf(.5)))
        val state = RadioState(seed, generatedIds = listOf("heard"), variety = 0)
        fun next(plays: List<PlayedTrack>) = Recommendations.continuePersonalRadio(
            catalog, state, plays, 1, mapOf("near seed" to .15), Random(2),
        ).tracks.single().track.id
        val complete = PlayedTrack("heard")
        assertEquals("near seed", next(listOf(complete)))
        assertEquals("near seed", next(listOf(PlayedTrack("heard", .02), complete)))
        assertEquals("like replay", next(listOf(complete, complete)))
    }

    @Test
    fun smartShufflePreservesPlayedPrefixAndEveryUpcomingOccurrence() {
        val played = track("played", 0.1)
        val current = track("current", 0.2)
        val next = track("next", 0.21)
        val duplicate = track("duplicate", 0.22)
        val queue = listOf(played, current, current, duplicate, duplicate, next, track("unknown"))
        val shuffled = Recommendations.smartShuffle(queue, 1, Random(0))
        assertEquals(queue.take(2), shuffled.take(2))
        assertEquals(queue.drop(2).groupingBy { it }.eachCount(), shuffled.drop(2).groupingBy { it }.eachCount())
        assertEquals(next, shuffled[2])
        assertEquals(queue, Recommendations.smartShuffle(queue, queue.lastIndex, Random(0)))
        assertTrue(Recommendations.smartShuffle(emptyList()).isEmpty())
    }

    @Test
    fun boundedShuffleKeepsAllOccurrencesInLargeQueues() {
        val entries = List(300) { track("track-$it", (it % 10) / 10.0) }
        val queue = entries + entries.take(50)
        val shuffled = Recommendations.smartShuffle(queue, 5, Random(1))
        assertEquals(queue.take(6), shuffled.take(6))
        assertEquals(queue.groupingBy { it }.eachCount(), shuffled.groupingBy { it }.eachCount())
    }

    private fun track(
        id: String,
        value: Double? = null,
        artist: String = id,
        album: String = id,
        hash: String = id,
        disc: Int = 1,
        position: Int = 1,
        starred: Boolean = false,
        version: Int = ANALYSIS_VERSION,
        opening: List<Double> = emptyList(),
        closing: List<Double> = emptyList(),
    ): AnalyzedTrack = AnalyzedTrack(
        CatalogTrack(id, id, artist, album, album, artist, disc = disc, position = position, starred = starred),
        value?.let { AudioAnalysis(hash, version, listOf(it), opening, closing) },
    )
}
