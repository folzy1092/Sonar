import XCTest
@testable import Sonar

final class TrackVersionSearchTests: XCTestCase {
    private func track(_ ref: String = "sc:1", artist: String = "  Artist   A ", title: String = " Song  (Clean) ",
                       explicit: Bool = false) -> Track {
        var item = makeTrack(ref, artist, title: title)
        item.explicit = explicit
        return item
    }

    func testYandexCleanEditionRequiresPositiveEvidence() {
        var original = track("ym:1", title: "Song (Explicit)", explicit: true)
        original.durationMs = 180_000
        original.available = true
        var clean = track("ym:2")
        clean.durationMs = 179_500
        clean.available = true
        var unmarked = clean
        unmarked.title = "Song"
        XCTAssertNil(YandexEditions.cleanVersion(of: original, in: [unmarked]))
        XCTAssertEqual(YandexEditions.cleanVersion(of: original, in: [unmarked, clean])?.ref, "ym:2")
    }

    func testYandexNamedCleanEditionRequiresPositiveCandidate() {
        var clean = track("ym:1", title: "Song (Clean)")
        clean.durationMs = 180_000
        clean.available = true
        var original = track("ym:2", title: "Song (Explicit)", explicit: true)
        original.durationMs = 179_500
        original.available = true
        clean.artists = [ArtistRef(ref: "yma:1", name: clean.artist, avatarURL: nil)]
        original.artists = clean.artists
        var sameName = original
        sameName.artists = [ArtistRef(ref: "yma:9", name: clean.artist, avatarURL: nil)]
        var unmarked = original
        unmarked.explicit = false
        var wrongArtist = original
        wrongArtist.artist = "Other"
        var long = original
        long.durationMs = 182_001
        var ambiguous = original
        ambiguous.title = "Song (Clean)"
        var noSourceMarker = clean
        noSourceMarker.title = "Song"
        XCTAssertTrue(YandexEditions.needsAlternate(clean, censor: false))
        XCTAssertFalse(YandexEditions.needsAlternate(clean, censor: true))
        XCTAssertTrue(YandexEditions.defersOpportunisticCache(clean, censor: false, offline: false,
            fresh: false, safe: false, broken: false, pinnedElsewhere: false))
        XCTAssertTrue(YandexEditions.defersOpportunisticCache(original, censor: true, offline: false,
            fresh: false, safe: false, broken: false, pinnedElsewhere: false))
        XCTAssertFalse(YandexEditions.defersOpportunisticCache(clean, censor: false, offline: true,
            fresh: false, safe: false, broken: false, pinnedElsewhere: false))
        XCTAssertFalse(YandexEditions.defersOpportunisticCache(clean, censor: false, offline: false,
            fresh: false, safe: false, broken: false, pinnedElsewhere: true))
        XCTAssertEqual(YandexEditions.query(clean), "\(clean.artist) Song")
        XCTAssertNil(YandexEditions.originalVersion(of: clean, in: [unmarked, wrongArtist, long, ambiguous, sameName]))
        XCTAssertNil(YandexEditions.originalVersion(of: noSourceMarker, in: [original]))
        var malformed = clean
        malformed.title = "Song (Clean]"
        XCTAssertFalse(YandexEditions.needsAlternate(malformed, censor: false))
        var unavailable = original
        unavailable.available = false
        XCTAssertNil(YandexEditions.originalVersion(of: clean, in: [unavailable]))
        var boundary = original
        boundary.title = "Song [Explicit]"
        boundary.durationMs = 182_000
        XCTAssertEqual(YandexEditions.originalVersion(of: clean, in: [boundary])?.ref, boundary.ref)
        XCTAssertEqual(YandexEditions.preferredVersion(of: clean, in: [unmarked, original], censor: false)?.ref, "ym:2")
    }

    func testUnknownSourceOnlySelectsUniqueExplicitRecordingWithBoundedRounding() {
        var unknown = track("ym:1", title: "Song")
        unknown.durationMs = 180_000
        unknown.artists = [ArtistRef(ref: "yma:1", name: unknown.artist, avatarURL: nil)]
        var original = unknown
        original.ref = "ym:2"
        original.explicit = true
        var other = original
        other.ref = "ym:3"
        var unknownCandidate = original
        unknownCandidate.explicit = false
        var wrong = original
        wrong.artists = [ArtistRef(ref: "yma:9", name: unknown.artist, avatarURL: nil)]
        var differentDuration = original
        differentDuration.durationMs += 1
        var unavailable = original
        unavailable.available = false
        XCTAssertTrue(YandexEditions.needsUnmarkedProbe(unknown))
        XCTAssertFalse(YandexEditions.needsAlternate(original, censor: false))
        var invalidRef = original
        invalidRef.ref = "ym:invalid"
        XCTAssertNil(YandexEditions.originalVersion(of: unknown, in: [invalidRef]))
        invalidRef.explicit = false
        XCTAssertFalse(YandexEditions.needsUnmarkedProbe(invalidRef))
        XCTAssertNil(YandexEditions.originalVersion(of: unknown, in: [unknownCandidate, wrong, differentDuration, unavailable]))
        XCTAssertEqual(YandexEditions.originalVersion(of: unknown, in: [differentDuration])?.ref, original.ref)
        differentDuration.durationMs = unknown.durationMs + 250
        XCTAssertEqual(YandexEditions.originalVersion(of: unknown, in: [differentDuration])?.ref, original.ref)
        differentDuration.durationMs = unknown.durationMs - 250
        XCTAssertEqual(YandexEditions.originalVersion(of: unknown, in: [differentDuration])?.ref, original.ref)
        differentDuration.durationMs = unknown.durationMs + 251
        XCTAssertNil(YandexEditions.originalVersion(of: unknown, in: [differentDuration]))
        differentDuration.durationMs = unknown.durationMs - 251
        XCTAssertNil(YandexEditions.originalVersion(of: unknown, in: [differentDuration]))
        XCTAssertEqual(YandexEditions.originalVersion(of: unknown, in: [original, original])?.ref, original.ref)
        var artworkVariant = original
        artworkVariant.coverURL = "https://example.invalid/fixture"
        XCTAssertEqual(YandexEditions.originalVersion(of: unknown, in: [original, artworkVariant])?.ref, original.ref)
        var conflictingAlbum = original
        conflictingAlbum.album = AlbumRef(ref: "ymalb:12", title: "Different Release")
        XCTAssertNil(YandexEditions.originalVersion(of: unknown, in: [original, conflictingAlbum]))
        XCTAssertNil(YandexEditions.originalVersion(of: unknown, in: [original, unavailable]))
        XCTAssertNil(YandexEditions.originalVersion(of: unknown, in: [original, unknownCandidate]))
        var unrelated = wrong
        unrelated.ref = "ym:9"
        var conflictingUnrelated = unrelated
        conflictingUnrelated.available = false
        XCTAssertNil(YandexEditions.originalVersion(of: unknown, in: [original, unrelated, conflictingUnrelated]))
        XCTAssertNil(YandexEditions.originalVersion(of: original, in: [other]))
        XCTAssertNil(YandexEditions.originalVersion(of: unknown, in: [original, other]))
        XCTAssertEqual(YandexEditions.originalVersion(of: unknown, in: [original])?.ref, "ym:2")
        XCTAssertNil(YandexEditions.cleanVersion(of: original, in: [unknown]))
    }

    func testUnmarkedLookupHasCooldownTTLAndAccountFence() {
        var cache = YandexEditions.LookupCache()
        let first = UUID(), second = UUID(), now = ContinuousClock().now
        guard case .probe(let ticket) = cache.begin("a", epoch: first, now: now) else { return XCTFail("first probe") }
        guard case .unavailable = cache.begin("b", epoch: first, now: now) else { return XCTFail("rate limit") }
        cache.finish("a", epoch: first, ticket: ticket, rows: [], now: now)
        guard case .rows(let rows) = cache.begin("a", epoch: first, now: now) else { return XCTFail("cached negative") }
        XCTAssertTrue(rows.isEmpty)
        guard case .probe(let newer) = cache.begin("a", epoch: second, now: now) else { return XCTFail("new scope") }
        cache.finish("a", epoch: first, ticket: ticket, rows: [], now: now)
        guard case .unavailable = cache.begin("a", epoch: second, now: now) else { return XCTFail("old completed ignored") }
        cache.finish("a", epoch: second, ticket: newer, rows: nil, now: now)
        guard case .probe = cache.begin("a", epoch: second, now: now.advanced(by: .seconds(11))) else {
            return XCTFail("short transient cooldown expires")
        }
    }

    func testPreparedEditionStampRejectsToggleAndABAWhileKeepingOfflineCopy() {
        let prepared = YandexEditions.PreferenceStamp(censor: true, revision: 3)
        XCTAssertTrue(prepared.matches(censor: true, revision: 3, offline: false))
        XCTAssertFalse(prepared.matches(censor: false, revision: 4, offline: false))
        XCTAssertFalse(prepared.matches(censor: true, revision: 5, offline: false))
        XCTAssertTrue(prepared.matches(censor: false, revision: 4, offline: true))
        let stale = prepared.matches(censor: false, revision: 4, offline: false)
        XCTAssertFalse(YandexEditions.allowsPreparedRoom(stampCurrent: stale, alreadyRunning: false))
        XCTAssertTrue(YandexEditions.allowsPreparedRoom(stampCurrent: stale, alreadyRunning: true))
        XCTAssertTrue(YandexEditions.allowsPreparedRoom(stampCurrent: true, alreadyRunning: false))
    }

    func testEditionIsDistinctFromFallbackToAnotherService() {
        XCTAssertTrue(FallbackVia(ref: "ym:2", service: .ym, from: .ym, reason: .preferred).isEdition)
        XCTAssertFalse(FallbackVia(ref: "ym:2", service: .ym, from: .sc, reason: .preferred).isEdition)
        XCTAssertFalse(FallbackVia(ref: "sc:2", service: .sc, from: .ym, reason: .failed).isEdition)
    }

    func testVersionRequestIsLiteralAndPreservesEditionMetadata() throws {
        let candidate = track()
        let seed = try XCTUnwrap(SearchSeed.forVersions(candidate, originatingOwner: "a|1", owner: "a|1",
                                                       offlineRevision: 7, offline: false))
        XCTAssertEqual(seed.text, "Artist A Song")
        XCTAssertEqual(candidate.title, " Song  (Clean) ")
        XCTAssertTrue(seed.versionLookup)
        XCTAssertEqual(candidate.ref, "sc:1")
        XCTAssertFalse(candidate.explicit, "absence of the marker is not a classification of the recording")
        var pending: SearchSeed? = seed
        XCTAssertEqual(SearchSeed.consume(seed, pending: &pending, owner: "a|1", offlineRevision: 7), seed.text)
        XCTAssertNil(pending)
        let explicit = track(explicit: true)
        XCTAssertEqual(SearchSeed.forVersions(explicit, originatingOwner: "a|1", owner: "a|1",
                                              offlineRevision: 7, offline: false)?.text, seed.text)
    }

    func testRefusesStaleOwnerOfflineAndLinkDisguisedAsTitle() {
        let candidate = track()
        XCTAssertNil(SearchSeed.forVersions(candidate, originatingOwner: "a|1", owner: "a|2", offlineRevision: 7, offline: false))
        XCTAssertNil(SearchSeed.forVersions(candidate, originatingOwner: "a|1", owner: "a|1", offlineRevision: 7, offline: true))
        XCTAssertNil(SearchSeed.forVersions(track(artist: "", title: "https://example.invalid/a"), originatingOwner: "a",
                                            owner: "a", offlineRevision: 0, offline: false))
        XCTAssertNil(SearchSeed.forVersions(track(artist: "", title: "   "), originatingOwner: "a",
                                            owner: "a", offlineRevision: 0, offline: false))
        XCTAssertNil(SearchSeed.versionQuery(track(artist: "", title: "Song")))
        XCTAssertNil(SearchSeed.versionQuery(track(artist: "Artist", title: "https://example.invalid/a")))
        XCTAssertNil(SearchSeed.versionQuery(track(artist: "Artist", title: "open.spotify.com/track/1")))
        XCTAssertNil(SearchSeed.versionQuery(track(artist: "Artist", title: String(repeating: "A", count: 513))))
        XCTAssertNotNil(SearchSeed.versionQuery(track(artist: "A", title: String(repeating: "Z", count: 510))))
        XCTAssertNil(SearchSeed.versionQuery(track(artist: "A", title: String(repeating: "🚀", count: 256))))
        for query in ["Artist SONG SPOTIFY:track:1", "Artist Sonar:foo",
                      "Artist x MUSIC.APPLE.COM/us/album/demo/42", "Artist https://www.deezer.com/album/42",
                      "Artist VK.COM/music/album/-30_77", "Artist x\u{0} Song", "Artist x\u{85} Song"] {
            XCTAssertFalse(SearchSeed.isVersionText(query), query)
        }
        XCTAssertTrue(SearchSeed.isVersionText("Artist A Song (Clean)"))
        let ym = try? XCTUnwrap(SearchSeed.forVersions(track("ym:8"), originatingOwner: "a", owner: "a", offlineRevision: 7, offline: false))
        XCTAssertEqual(ym?.versionOrigin, .ym)
        // The text-only gate must not break normal link parsing/import when the user explicitly exits the mode.
        XCTAssertNotNil(ExternalCatalogLink.parse("https://music.apple.com/us/album/demo/42"))
        XCTAssertNotNil(ExternalCatalogLink.parse("https://www.deezer.com/album/42"))
    }

    func testOnlyOneTerminalEditionLabelMayBeOmittedAfterValidation() {
        for title in ["Song (Clean)", "Song[CenSored]", "Song [EXPLICIT]"] {
            XCTAssertEqual(SearchSeed.versionQuery(track(artist: "Artist", title: title)), "Artist Song")
        }
        for title in ["(Clean)", "Song (Radio Edit)", "Song (Remix)", "Song (Live)", "Song (Clean) other",
                      "Song (Clеan)", "Song [Clean", "Song clean"] {
            XCTAssertEqual(SearchSeed.versionQuery(track(artist: "Artist", title: title)), "Artist " + title)
        }
        XCTAssertEqual(SearchSeed.versionQuery(track(artist: "Artist", title: "Song [Clean] (Explicit)")), "Artist Song [Clean]")
        XCTAssertNil(SearchSeed.versionQuery(track(artist: "Artist", title: String(repeating: "A", count: 505) + " (Clean)")))
        XCTAssertNil(SearchSeed.versionQuery(track(artist: "Artist", title: "spotify:track:1 (Clean)")))
    }

    func testExplicitChoiceQueuesOnlyOneVersionWithoutChangingOrdinarySearch() throws {
        let source = [track("sc:1"), track("ym:2"), track("yt:3")]
        let chosen = try XCTUnwrap(SearchSeed.playbackSelection(source, at: 1, versionLookup: true))
        XCTAssertEqual(chosen.tracks.map(\.ref), ["ym:2"])
        XCTAssertEqual(chosen.at, 0)
        let normal = try XCTUnwrap(SearchSeed.playbackSelection(source, at: 1, versionLookup: false))
        XCTAssertEqual(normal.tracks, source)
        XCTAssertEqual(normal.at, 1)
        XCTAssertNil(SearchSeed.playbackSelection(source, at: 8, versionLookup: true))
        var unavailable = source
        unavailable[1].available = false
        XCTAssertNil(SearchSeed.playbackSelection(unavailable, at: 1, versionLookup: true))
        XCTAssertNotNil(SearchSeed.playbackSelection(unavailable, at: 1, versionLookup: false), "ordinary existing fallback behavior remains")
    }

    func testDoesNotReplaceAnyRowOrMislabelUnknownVersion() throws {
        let seed = try XCTUnwrap(SearchSeed.forVersions(track(title: "Song"), originatingOwner: "a",
                                                       owner: "a", offlineRevision: 7, offline: false))
        let rows = [track("sc:1", title: "Song", explicit: false), track("ym:2", title: "Song", explicit: true)]
        let result = try XCTUnwrap(seed.results(rows, more: nil, owner: "a", offlineRevision: 7))
        XCTAssertEqual(Set(result.tracks.map(\.ref)), Set(rows.map(\.ref)))
        XCTAssertEqual(result.tracks.first { $0.ref == "sc:1" }?.explicit, false)
        XCTAssertEqual(result.tracks.first { $0.ref == "ym:2" }?.explicit, true)
        XCTAssertNil(seed.results(rows, more: nil, owner: "a", offlineRevision: 8))
        XCTAssertNil(seed.results(rows, more: nil, owner: "b", offlineRevision: 7))
    }
}
