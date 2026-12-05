import XCTest
@testable import Sonar

// «Sonar Mix офлайн» — порт `windows/src/lib/offline-mix.test.ts` на тех же данных. Менять в обоих местах.

private struct Cand: MixCandidate, Equatable {
    var ref: String
    var artist: String
}

final class OfflineMixTests: XCTestCase {
    private let now = 1_000.0 * 86_400_000
    private let day = 86_400_000.0

    private func tr(_ ref: String, _ artist: String? = nil) -> Cand { Cand(ref: ref, artist: artist ?? ref) }

    private func input(liked: Set<String> = [], signals: [MixSignalLike] = [], recentTags: [String] = []) -> MixInput {
        MixInput(liked: liked, signals: signals, recentTags: recentTags, now: now)
    }

    func testTagAffinityShareOfRecentTags() {
        XCTAssertEqual(OfflineMix.tagAffinity(["lofi", "rock"], recent: ["lofi"]), 0.5)
        XCTAssertEqual(OfflineMix.tagAffinity([], recent: ["lofi"]), 0)
        XCTAssertEqual(OfflineMix.tagAffinity(["lofi"], recent: []), 0)
    }

    func testLikedWithoutHistoryBeatsStranger() {
        XCTAssertGreaterThan(OfflineMix.score(nil, liked: true, recent: [], now: now),
                             OfflineMix.score(nil, liked: false, recent: [], now: now))
    }

    func testSkipsLowerTheTrack() {
        let clean = OfflineMix.score(MixSignalLike(ref: "a", plays: 5, lastPlayed: now - 10 * day), liked: false, recent: [], now: now)
        let skipped = OfflineMix.score(MixSignalLike(ref: "a", plays: 5, lastPlayed: now - 10 * day, skips: 5), liked: false, recent: [], now: now)
        XCTAssertLessThan(skipped, clean)
    }

    func testJustPlayedDoesNotCrawForward() {
        let minuteAgo = OfflineMix.score(MixSignalLike(ref: "a", plays: 3, lastPlayed: now - 60_000), liked: false, recent: [], now: now)
        let dayAgo = OfflineMix.score(MixSignalLike(ref: "a", plays: 3, lastPlayed: now - day), liked: false, recent: [], now: now)
        XCTAssertLessThan(minuteAgo, dayAgo)
    }

    func testRankWithoutRandomness() {
        let pool = [tr("x"), tr("liked"), tr("played"), tr("tagged")]
        let got = OfflineMix.rank(pool, input: input(
            liked: ["liked"],
            signals: [MixSignalLike(ref: "played", plays: 20, lastPlayed: now - 3 * day), MixSignalLike(ref: "tagged", tags: ["lofi"])],
            recentTags: ["lofi", "lofi"]
        )) { 0 }
        XCTAssertEqual(got.map(\.ref), ["played", "liked", "tagged", "x"])
    }

    func testRankKeepsOnlyPoolAndLength() {
        let pool = (0..<(OfflineMix.length + 10)).map { tr("r\($0)") }
        let got = OfflineMix.rank(pool, input: input(signals: [MixSignalLike(ref: "чужой", plays: 100)])) { Double.random(in: 0..<1) }
        XCTAssertEqual(got.count, OfflineMix.length)
        XCTAssertTrue(got.allSatisfy { $0.ref.hasPrefix("r") })
    }

    func testRandomnessReordersEquals() {
        var seq = [0.1, 0.9, 0.5][...]
        let got = OfflineMix.rank([tr("a"), tr("b"), tr("c")], input: input()) { seq.popFirst() ?? 0 }
        XCTAssertEqual(got.map(\.ref), ["b", "c", "a"])
    }

    func testEqualScoresKeepPoolOrder() {
        let got = OfflineMix.rank([tr("a"), tr("b"), tr("c")], input: input()) { 0 }
        XCTAssertEqual(got.map(\.ref), ["a", "b", "c"])
    }

    func testSpreadArtistsNoRepeatWhileOthersLeft() {
        let got = OfflineMix.spreadArtists([tr("1", "A"), tr("2", "A"), tr("3", "B"), tr("4", "A")])
        XCTAssertEqual(got.map(\.artist), ["A", "B", "A", "A"])
    }

    // MARK: сигналы из истории телефона

    func testBuildSignalsFromHistory() {
        let at = Date(timeIntervalSince1970: 1_000)
        let later = Date(timeIntervalSince1970: 5_000)
        let signals = [
            PlaySignal(ref: "a", artists: ["x"], kind: .play, weight: 1, at: at),
            PlaySignal(ref: "a", artists: ["x"], kind: .finish, weight: 1, at: later),
            PlaySignal(ref: "a", artists: ["x"], kind: .play, weight: 1, at: later),
            PlaySignal(ref: "a", artists: ["x"], kind: .skip, weight: 1, at: at),
            PlaySignal(ref: "чужой", artists: ["y"], kind: .play, weight: 1, at: at),
        ]
        var a = makeTrack("a", "Artist")
        a.tags = "Lo-Fi, chill 2016"
        let built = OfflineMixSignals.build(refs: ["a", "b"], signals: signals, tracks: [a], recent: [a])
        XCTAssertEqual(built.signals.map(\.ref), ["a", "b"])
        XCTAssertEqual(built.signals[0].plays, 2, "дослушанное не считается вторым прослушиванием")
        XCTAssertEqual(built.signals[0].skips, 1)
        XCTAssertEqual(built.signals[0].lastPlayed, 5_000_000)
        XCTAssertEqual(built.signals[1], MixSignalLike(ref: "b"))
        XCTAssertEqual(built.recentTags, ["lofi", "chill"])
    }

    func testTagsParseSimplified() {
        XCTAssertEqual(OfflineMixTags.parse("Hip-hop & Rap, Cloud Rap", own: []), ["hiphop", "rap", "cloud"])
        XCTAssertEqual(OfflineMixTags.parse("2016 808 ab", own: []), [])
        XCTAssertEqual(OfflineMixTags.parse("kino rock", own: ["kino"]), ["rock"])
        XCTAssertEqual(OfflineMixTags.parse((1...12).map { "tag\($0)" }.joined(separator: ","), own: []).count, OfflineMixTags.maxTags)
    }
}
