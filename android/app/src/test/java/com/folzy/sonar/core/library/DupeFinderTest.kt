package com.folzy.sonar.core.library

import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistSpot
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class DupeFinderTest {
    private fun track(
        ref: String,
        title: String = "Song",
        artist: String = "Artist",
        durationMs: Int = 200_000,
        available: Boolean = true,
    ) = Track(ref = ref, title = title, artist = artist, durationMs = durationMs, available = available)

    private fun refs(groups: List<DupeGroup>) = groups.map { group -> group.tracks.map { it.ref } }

    // region Критерии

    @Test
    fun sameRefTwiceIsADupeEvenWithDifferentMetadata() {
        val groups = DupeFinder.groups(listOf(track("ym:1"), track("ym:2", "Other", "Someone"), track("ym:1", "Changed", "X")), newestFirst = false)

        assertEquals(listOf(listOf("ym:1", "ym:1")), refs(groups))
        assertEquals(listOf(0, 2), groups[0].indices)
    }

    @Test
    fun sameTrackOnAnotherServiceWithinThreeSecondsIsADupe() {
        val groups = DupeFinder.groups(listOf(track("sc:1", durationMs = 200_000), track("ym:1", durationMs = 202_900)), newestFirst = false)

        assertEquals(1, groups.size)
        assertEquals(2, groups[0].tracks.size)
    }

    @Test
    fun durationFarApartIsNotADupe() {
        val groups = DupeFinder.groups(listOf(track("sc:1", durationMs = 200_000), track("ym:1", durationMs = 204_000)), newestFirst = false)

        assertTrue(groups.isEmpty())
    }

    @Test
    fun differentArtistIsNotADupe() {
        val groups = DupeFinder.groups(listOf(track("sc:1", artist = "One"), track("ym:1", artist = "Two")), newestFirst = false)

        assertTrue(groups.isEmpty())
    }

    @Test
    fun differentNumbersInTitleAreNotADupe() {
        val groups = DupeFinder.groups(listOf(track("ym:1", "Song Part 1"), track("yt:1", "Song Part 2")), newestFirst = false)

        assertTrue(groups.isEmpty())
    }

    @Test
    fun leadingZerosInNumbersAreIgnored() {
        val groups = DupeFinder.groups(listOf(track("ym:1", "Song 01"), track("yt:1", "Song 1")), newestFirst = false)

        assertEquals(1, groups.size)
    }

    @Test
    fun versionWordsMustMatch() {
        val groups = DupeFinder.groups(listOf(track("ym:1", "Song"), track("yt:1", "Song (Remix)")), newestFirst = false)

        assertTrue(groups.isEmpty())
    }

    @Test
    fun sameVersionWordsMatch() {
        val groups = DupeFinder.groups(listOf(track("ym:1", "Song (Sped Up)"), track("yt:1", "Song - Sped up")), newestFirst = false)

        assertEquals(1, groups.size)
    }

    @Test
    fun unknownDurationNeedsTheSameCleanTitle() {
        val sameTitle = DupeFinder.groups(listOf(track("ym:1", "Song", durationMs = 0), track("yt:1", "Song (Official Video)", durationMs = 200_000)), newestFirst = false)
        val closeTitle = DupeFinder.groups(
            listOf(track("ym:1", "Longer Title Here", durationMs = 0), track("yt:1", "Longer Title Heree", durationMs = 200_000)),
            newestFirst = false,
        )

        assertEquals(1, sameTitle.size)
        assertTrue(closeTitle.isEmpty())
    }

    @Test
    fun closeTitleWithKnownDurationIsADupe() {
        val groups = DupeFinder.groups(
            listOf(track("ym:1", "Longer Title Here", durationMs = 200_000), track("yt:1", "Longer Title Heree", durationMs = 200_500)),
            newestFirst = false,
        )

        assertEquals(1, groups.size)
    }

    @Test
    fun titleIsNormalizedBeforeComparison() {
        val groups = DupeFinder.groups(listOf(track("ym:1", "Don't Stop!"), track("yt:1", "DONT  STOP")), newestFirst = false)
        val yo = DupeFinder.groups(listOf(track("ym:1", "Ёлка"), track("yt:1", "елка")), newestFirst = false)

        assertEquals(1, groups.size)
        assertEquals(1, yo.size)
    }

    @Test
    fun artistsFromListAndSplitNamesBothCount() {
        val first = track("ym:1", artist = "Main, Guest").copy(artists = listOf(ArtistRef("yma:1", "Main"), ArtistRef("yma:2", "Guest")))
        val second = track("yt:1", artist = "Guest")

        assertEquals(1, DupeFinder.groups(listOf(first, second), newestFirst = false).size)
    }

    @Test
    fun soundCloudReuploadMatchesOriginal() {
        val original = track("ym:1", "Song", "Artist")
        val reupload = track("sc:1", "Artist - Song", "SomeUploader")

        assertEquals(1, DupeFinder.groups(listOf(original, reupload), newestFirst = false).size)
    }

    @Test
    fun duplicateOfDuplicateJoinsOneGroup() {
        // 1 ~ 2 (±3 с), 2 ~ 3 (±3 с), 1 !~ 3 по длительности, но группа одна
        val groups = DupeFinder.groups(
            listOf(track("sc:1", durationMs = 200_000), track("ym:1", durationMs = 202_500), track("yt:1", durationMs = 205_000)),
            newestFirst = false,
        )

        assertEquals(1, groups.size)
        assertEquals(3, groups[0].tracks.size)
    }

    @Test
    fun uniqueTracksGiveNoGroupsAndGroupsKeepListOrder() {
        val tracks = listOf(
            track("ym:10", "Alpha", "A"), track("ym:20", "Beta", "B"), track("ym:30", "Gamma", "C"),
            track("ym:20", "Beta", "B"), track("ym:10", "Alpha", "A"),
        )

        val groups = DupeFinder.groups(tracks, newestFirst = false)

        assertEquals(listOf(listOf("ym:10", "ym:10"), listOf("ym:20", "ym:20")), refs(groups))
        assertTrue(DupeFinder.groups(tracks.take(3), newestFirst = false).isEmpty())
        assertTrue(DupeFinder.groups(emptyList(), newestFirst = false).isEmpty())
    }

    // endregion

    // region Кого оставить

    @Test
    fun availableBeatsBetterQuality() {
        val groups = DupeFinder.groups(listOf(track("ym:1", available = false), track("sc:1")), newestFirst = false)

        assertEquals("sc:1", groups[0].keep.ref)
        assertEquals(listOf("ym:1"), groups[0].extra.map { it.ref })
    }

    @Test
    fun betterQualityServiceIsKept() {
        val groups = DupeFinder.groups(listOf(track("sc:1"), track("yt:1"), track("ym:1")), newestFirst = false)

        assertEquals(listOf("ym:1", "sc:1", "yt:1"), refs(groups)[0])
        assertEquals(listOf(2, 0, 1), groups[0].indices)
    }

    @Test
    fun sameQualityKeepsUpperInPlaylistAndLowerInLiked() {
        val tracks = listOf(track("ym:1"), track("ym:2", "Other", "Other"), track("ym:1"))

        val playlist = DupeFinder.groups(tracks, newestFirst = false)
        val liked = DupeFinder.groups(tracks, newestFirst = true)

        assertEquals(listOf(0, 2), playlist[0].indices)
        assertEquals(listOf(2, 0), liked[0].indices)
    }

    // endregion

    // region DupePick

    private fun spotGroups(): List<DupeSpotGroup> = DupePick.groups(
        listOf(track("sc:1"), track("ym:5", "Zzz", "Q"), track("ym:1"), track("yt:1")),
        newestFirst = false,
    )

    @Test
    fun pickGroupsCarryListPositions() {
        val groups = spotGroups()

        assertEquals(1, groups.size)
        assertEquals(listOf(2, 0, 3), groups[0].items.map { it.index })
        assertEquals(2, groups[0].id)
        assertEquals("ym:1", groups[0].keeper?.track?.ref)
        assertEquals(2, DupePick.extraCount(groups))
    }

    @Test
    fun initialMarksAreEveryoneButFirst() {
        assertEquals(setOf(0, 3), DupePick.initialMarks(spotGroups()))
    }

    @Test
    fun spotsAreSortedByPositionAndOnlyMarked() {
        val groups = spotGroups()

        assertEquals(listOf(0, 3), DupePick.spots(groups, DupePick.initialMarks(groups)).map { it.index })
        assertEquals(listOf(3), DupePick.spots(groups, setOf(3, 99)).map { it.index })
    }

    @Test
    fun toggleNeverMarksTheLastKeptTrack() {
        val group = spotGroups()[0]
        val marks = DupePick.initialMarks(listOf(group)) // осталась одна копия — #2

        assertEquals(marks, DupePick.toggled(marks, group, 2))
        assertEquals(setOf(3), DupePick.toggled(marks, group, 0)) // снять отметку можно
        assertEquals(setOf(0), DupePick.toggled(setOf(0, 3), group, 3))
        assertEquals(marks, DupePick.toggled(marks, group, 77)) // чужого места в группе нет
    }

    @Test
    fun toggleCanMarkWhileTwoAreKept() {
        val group = spotGroups()[0]

        assertEquals(setOf(0, 3), DupePick.toggled(setOf(0), group, 3))
        assertEquals(2, DupePick.kept(group, setOf(0)))
    }

    @Test
    fun keepingOnlyMarksTheRest() {
        val group = spotGroups()[0]

        assertEquals(setOf(2, 3), DupePick.keepingOnly(setOf(0, 3), group, 0))
        assertEquals(setOf(0, 3), DupePick.keepingOnly(emptySet(), group, 2))
        assertEquals(setOf(5), DupePick.keepingOnly(setOf(5), group, 77))
    }

    @Test
    fun reasonsExplainWhyTrackIsADupe() {
        val keeper = track("ym:1")

        assertEquals(DupeReason.Same, DupePick.reason(track("ym:1"), keeper))
        assertEquals(DupeReason.Service, DupePick.reason(track("sc:9"), keeper))
        assertEquals(DupeReason.Similar, DupePick.reason(track("ym:9"), keeper))
    }

    @Test
    fun keeperReasonPrefersAvailabilityThenQuality() {
        fun group(vararg tracks: Track) = DupeSpotGroup(tracks.mapIndexed { i, t -> DupeItem(i, t) })

        assertEquals(DupeKeepReason.Available, DupePick.keeperReason(group(track("sc:1"), track("ym:1", available = false))))
        assertEquals(DupeKeepReason.Quality, DupePick.keeperReason(group(track("ym:1"), track("sc:1"))))
        assertEquals(DupeKeepReason.Earlier, DupePick.keeperReason(group(track("ym:1"), track("ym:2"))))
        assertEquals(DupeKeepReason.Earlier, DupePick.keeperReason(DupeSpotGroup(emptyList())))
    }

    // endregion

    // region Убрать отмеченные

    @Test
    fun removalOpensMassDeleteWindowBeforeRemovingOnlyWhenSpotsAreReal() {
        val list = listOf(track("sc:1"), track("sc:2"), track("sc:1"))
        val spots = listOf(PlaylistSpot(2, list[2]), PlaylistSpot(1, list[1]))
        val calls = mutableListOf<String>()

        val removed = DupeRemoval.run(spots, list, { calls += "allow:$it" }, { calls += "remove"; it })

        assertEquals(listOf("allow:2", "remove"), calls)
        assertEquals(spots, removed)
    }

    @Test
    fun removalSkipsMassDeleteWindowWhenListAlreadyChanged() {
        val list = listOf(track("sc:1"), track("sc:9"))
        val stale = listOf(PlaylistSpot(1, track("sc:2")), PlaylistSpot(5, track("sc:3")))
        val calls = mutableListOf<String>()

        val removed = DupeRemoval.run(stale, list, { calls += "allow:$it" }, { calls += "remove"; it })

        assertTrue(calls.isEmpty())
        assertTrue(removed.isEmpty())
    }

    @Test
    fun removalCountsOnlySpotsStillMatchingTheList() {
        val list = listOf(track("sc:1"), track("sc:2"))
        val spots = listOf(PlaylistSpot(0, list[0]), PlaylistSpot(1, track("sc:7")))
        var counted = -1

        DupeRemoval.run(spots, list, { counted = it }, { it })

        assertEquals(1, counted)
    }

    // endregion
}
