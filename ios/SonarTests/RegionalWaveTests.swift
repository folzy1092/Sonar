import XCTest
@testable import Sonar

@MainActor
final class RegionalWaveTests: XCTestCase {
    private func row(_ ref: String, profile: String, released: String? = nil, uploaded: String? = nil,
                     available: Bool = true) -> RegionalWaveItem {
        RegionalWaveItem(profile: profile, track: makeTrack(ref, profile, available: available),
                         release: released, upload: uploaded)
    }

    func testTasteIsDefaultAndNeverUsesARoster() {
        XCTAssertTrue(WaveDiscovery.taste.profiles.isEmpty)
        XCTAssertTrue(Set(WaveDiscovery.us.profiles).isDisjoint(with: WaveDiscovery.ru.profiles))
        XCTAssertEqual(WaveDiscovery.initial, .taste)
    }

    func testRegionalPlayIsFailClosedWithoutAConnectedStreamPolicy() {
        XCTAssertTrue(WaveDiscovery.initial.canStartPlayback)
        XCTAssertFalse(WaveDiscovery.us.canStartPlayback)
        XCTAssertFalse(WaveDiscovery.ru.canStartPlayback)
    }

    func testLineupPartitionsRegionAndHonorsDislikesAndProvider() {
        let us = "lil_peep"
        let ru = "gonefludda"
        let fixture = [
            row("sc:good", profile: us),
            row("sc:good", profile: us),
            row("sc:russian", profile: ru),
            row("sc:other-profile", profile: "unverified-fixture"),
            row("ym:wrong-provider", profile: us),
            row("sc:dislike", profile: us),
            row("sc:unavailable", profile: us, available: false),
            row("sc:never", profile: "slayr")
        ]
        let usPicks = RegionalWavePlan.lineup(fixture, region: .us, today: 100, disliked: ["sc:dislike"],
            neverArtists: [ArtistPrefs.key("slayr")], profileOrder: WaveDiscovery.us.profiles)
        XCTAssertEqual(usPicks.map(\.track.ref), ["sc:good"])
        let ruPicks = RegionalWavePlan.lineup(fixture, region: .ru, today: 100, disliked: [],
            neverArtists: [], profileOrder: WaveDiscovery.ru.profiles)
        XCTAssertEqual(ruPicks.map(\.track.ref), ["sc:russian"])
        let empty = RegionalWavePlan.lineup(Array(usPicks), region: .ru, today: 100, disliked: [],
            neverArtists: [], profileOrder: WaveDiscovery.ru.profiles)
        XCTAssertTrue(empty.isEmpty, "An empty scene is never filled from the other one")
    }

    func testReleaseDateIsNotItsUploadDateAndArtistsAreInterleaved() {
        let today = WaveMath.dayNumber("2026-12-17")!
        let us = "lil_peep"
        let other = "slayr"
        let reupload = row("sc:reissue", profile: us, released: "2016-12-17", uploaded: "2026-12-17")
        let published = row("sc:upload", profile: us, uploaded: "2026-12-16")
        let release = row("sc:release", profile: other, released: "2026-12-16")
        let second = row("sc:second", profile: other)
        XCTAssertEqual(reupload.rank(today: today), 2)
        XCTAssertEqual(published.rank(today: today), 1)
        XCTAssertEqual(release.rank(today: today), 0)
        let picks = RegionalWavePlan.lineup([reupload, published, release, second], region: .us, today: today,
            disliked: [], neverArtists: [], profileOrder: [us, other])
        XCTAssertEqual(picks.map(\.track.ref), ["sc:release", "sc:upload", "sc:reissue", "sc:second"])
    }

    func testCacheDoesNotCrossChoiceAccountOrOfflineBoundary() {
        let start = Date(timeIntervalSince1970: 100_000)
        let first = RegionalWaveScope(choice: .us, appAccount: "a", providerAccount: "sc-first")
        let otherRegion = RegionalWaveScope(choice: .ru, appAccount: "a", providerAccount: "sc-first")
        let otherProvider = RegionalWaveScope(choice: .us, appAccount: "a", providerAccount: "sc-other")
        let otherUser = RegionalWaveScope(choice: .us, appAccount: "b", providerAccount: "sc-first")
        let fixture = [row("sc:good", profile: "lil_peep")]
        var cache = RegionalWaveCache()
        cache.store(fixture, scope: first, now: start)
        cache.store(fixture, scope: otherRegion, now: start) // wrong scene must not poison a cache entry
        XCTAssertEqual(cache.lookup(first, now: start, offline: false)?.first?.track.ref, "sc:good")
        for miss in [otherRegion, otherProvider, otherUser] {
            XCTAssertNil(cache.lookup(miss, now: start, offline: false))
        }
        XCTAssertNil(cache.lookup(first, now: start, offline: true))
        XCTAssertNil(cache.lookup(first, now: start.addingTimeInterval(901), offline: false))
        XCTAssertNil(cache.lookup(first, now: start.addingTimeInterval(-1), offline: false))
    }

    func testLateResultCannotStartAnotherQueueAccountOrSelection() {
        let original = RegionalWaveLease(choice: .us, appAccount: "a", queue: 1, intent: 2)
        XCTAssertTrue(original.canPublish(against: original, offline: false, inRoom: false, remote: false))
        for stale in [
            RegionalWaveLease(choice: .ru, appAccount: "a", queue: 1, intent: 2),
            RegionalWaveLease(choice: .us, appAccount: "b", queue: 1, intent: 2),
            RegionalWaveLease(choice: .us, appAccount: "a", queue: 2, intent: 2),
            RegionalWaveLease(choice: .us, appAccount: "a", queue: 1, intent: 3)
        ] {
            XCTAssertFalse(original.canPublish(against: stale, offline: false, inRoom: false, remote: false))
        }
        XCTAssertFalse(original.canPublish(against: original, offline: true, inRoom: false, remote: false))
        XCTAssertFalse(original.canPublish(against: original, offline: false, inRoom: true, remote: false))
        XCTAssertFalse(original.canPublish(against: original, offline: false, inRoom: false, remote: true))
    }
}
