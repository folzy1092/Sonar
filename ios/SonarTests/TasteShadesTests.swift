import XCTest
@testable import Sonar

/// Оттенки вкуса — те же примеры, что `windows/src/lib/taste-shades.test.ts` (правила общие).
final class TasteShadesTests: XCTestCase {
    private func art(_ key: String, _ plays: Int, recent: Int = 0, liked: Int = 0, skips: Int = 0,
                     covers: [String]? = nil) -> ShadeArtist {
        ShadeArtist(key: key, name: key.uppercased(), plays: plays, recent: recent, liked: liked, skips: skips,
                    covers: covers ?? ["c-\(key)"])
    }

    func testLinkedGroupTogetherLonelyAlone() {
        let g = TasteShades.groups([art("a", 50), art("b", 30), art("c", 10), art("d", 5)],
                                   [ShadeEdge(a: "a", b: "b", w: 1), ShadeEdge(a: "b", b: "c", w: 1)])
        XCTAssertEqual(g, [["a", "b", "c"], ["d"]])
    }

    func testWeakBridgeDoesNotMerge() {
        let a = [art("a1", 40), art("a2", 30), art("a3", 20), art("b1", 35), art("b2", 25), art("b3", 15)]
        let e = [("a1", "a2"), ("a2", "a3"), ("a1", "a3"), ("b1", "b2"), ("b2", "b3"), ("b1", "b3")]
            .map { ShadeEdge(a: $0.0, b: $0.1, w: 3) } + [ShadeEdge(a: "a3", b: "b3", w: 0.5)]
        let g = Set(TasteShades.groups(a, e).map { $0.sorted() })
        XCTAssertEqual(g, [["a1", "a2", "a3"], ["b1", "b2", "b3"]])
    }

    func testSharesTailOrder() {
        let v = TasteShades.view([art("a", 60), art("b", 39), art("tiny", 1), art("liked-only", 0, liked: 2)],
                                 [ShadeEdge(a: "a", b: "liked-only", w: 1)], prefs: [:])
        XCTAssertEqual(v.total, 100)
        XCTAssertEqual(v.shades.map(\.id), ["shade:a", "shade:b", "shade:tiny"])
        XCTAssertEqual(v.shades.map(\.share), [60, 39, 1])
        XCTAssertEqual(v.shades[0].keys, ["a", "liked-only"])
        let v2 = TasteShades.view([art("a", 300), art("b", 199), art("tiny", 1)], [], prefs: [:])
        XCTAssertEqual(v2.rest?.share, 0)
        XCTAssertEqual(v2.rest?.count, 1)
    }

    func testAtMostTwelve() {
        let a = (0 ..< 15).map { art(String(format: "x%02d", $0), 100 - $0) }
        let v = TasteShades.view(a, [], prefs: [:])
        XCTAssertEqual(v.shades.count, 12)
        XCTAssertEqual(v.rest?.count, 3)
    }

    func testNames() {
        let three = TasteShades.view([art("a", 3), art("b", 2), art("c", 1)],
                                     [ShadeEdge(a: "a", b: "b", w: 1), ShadeEdge(a: "b", b: "c", w: 1)], prefs: [:])
        XCTAssertEqual(three.shades[0].names, ["A", "B", "C"])
        XCTAssertEqual(three.shades[0].more, 0)
        let five = TasteShades.view(["a", "b", "c", "d", "e"].enumerated().map { art($0.element, 10 - $0.offset) },
                                    ["b", "c", "d", "e"].map { ShadeEdge(a: "a", b: $0, w: 1) }, prefs: [:])
        XCTAssertEqual(five.shades[0].names, ["A", "B"])
        XCTAssertEqual(five.shades[0].more, 3)
    }

    func testEmptyAndCollage() {
        XCTAssertEqual(TasteShades.view([], [], prefs: [:]), TasteView(shades: [], rest: nil, total: 0))
        XCTAssertEqual(TasteShades.covers([art("a", 1, covers: ["1", "2"]), art("b", 1, covers: ["1", "3", "4"]),
                                          art("c", 1, covers: ["5"])]), ["1", "5", "2", "3"])
    }

    func testLevelMajorityAndApply() {
        let less = ArtistPref(name: "A", level: .less)
        XCTAssertEqual(TasteShades.level(["a", "b", "c"], prefs: ["a": less, "b": ArtistPref(name: "B", level: .less)]), .less)
        XCTAssertNil(TasteShades.level(["a", "b"], prefs: ["a": less]))
        XCTAssertEqual(TasteShades.level(["a", "b", "c"], prefs: [:]), .mid)
        let p = TasteShades.with([:], names: ["A", "B"], level: .never)
        XCTAssertEqual(p, ["a": ArtistPref(name: "A", level: .never), "b": ArtistPref(name: "B", level: .never)])
        XCTAssertEqual(TasteShades.with(p, names: ["A", "B"], level: .mid), [:])
    }

    func testHints() {
        let now: Int64 = 1_000 * TasteShades.hintHideMs
        let a = [art("fresh", 5, recent: 4), art("fresh2", 4, recent: 3), art("skipped", 2, skips: 4)]
        let hints = TasteShades.hints(a, prefs: [:], around: [AroundCandidate(name: "Neighbour", from: "A")], hidden: [:], now: now)
        XCTAssertEqual(hints.map(\.kind), [.listening, .around, .skips])
        XCTAssertEqual(hints.map(\.key), ["fresh", "neighbour", "skipped"])
        XCTAssertEqual(hints.map(\.level), [.more, .more, .less])

        let one = [art("fresh", 5, recent: 4)]
        XCTAssertTrue(TasteShades.hints(one, prefs: ["fresh": ArtistPref(name: "FRESH", level: .more)], around: [], hidden: [:], now: now).isEmpty)
        let hidden = TasteShades.hide([:], id: "listening:fresh", now: now)
        XCTAssertTrue(TasteShades.hints(one, prefs: [:], around: [], hidden: hidden, now: now + 1000).isEmpty)
        XCTAssertEqual(TasteShades.hints(one, prefs: [:], around: [], hidden: hidden, now: now + TasteShades.hintHideMs).count, 1)
        XCTAssertEqual(TasteShades.hide(["old": 0], id: "x", now: now), ["x": now])
    }

    func testReleaseKeys() {
        let v = TasteShades.view([art("big", 98), art("lonely", 1), art("one", 1)], [], prefs: [:])
        let keys = TasteShades.releaseKeys(v, prefs: ["one": ArtistPref(name: "One", level: .more),
                                                      "big": ArtistPref(name: "Big", level: .less)], follows: ["Follow Me"])
        XCTAssertEqual(keys, ["follow me", "one"])
    }

    func testSourcesFromLog() {
        let now = Date(timeIntervalSince1970: 2_000_000_000)
        func tr(_ ref: String, _ names: [String], _ cover: String) -> Track {
            Track(ref: ref, title: ref, artist: names.joined(separator: ", "), artists: names.map { ArtistRef(ref: "sca:\($0)", name: $0) },
                  album: nil, durationMs: 1000, coverURL: cover, url: nil, explicit: false, available: true)
        }
        let t1 = tr("sc:1", ["Lil Peep", "XXX"], "c1")
        let t2 = tr("sc:2", ["Lil Peep"], "c2")
        let rows = [PlayRow(ref: "sc:1", artist: "Lil Peep", at: now, ms: 1000),
                    PlayRow(ref: "sc:2", artist: "Lil Peep", at: now, ms: 1000),
                    PlayRow(ref: "sc:2", artist: "Lil Peep", at: now.addingTimeInterval(-100 * 86_400), ms: 1000)]
        let skip = PlaySignal(ref: "sc:9", artists: ["other"], kind: .skip, weight: 1, at: now)
        let src = TasteSources.build(rows: rows, tracks: ["sc:1": t1, "sc:2": t2], liked: [t1], signals: [skip], now: now)
        let peep = src.artists.first { $0.key == "lil peep" }
        XCTAssertEqual(peep?.plays, 2)
        XCTAssertEqual(peep?.liked, 1)
        XCTAssertEqual(peep?.covers, ["c1", "c2"])
        XCTAssertEqual(src.artists.first { $0.key == "other" }?.skips, 1)
        XCTAssertEqual(src.edges, [ShadeEdge(a: "lil peep", b: "xxx", w: 1)])
    }

    func testReleaseRefsFollowAllowAndBlock() {
        let t = Track(ref: "sc:1", title: "t", artist: "Big", artists: [ArtistRef(ref: "sca:1", name: "Big"), ArtistRef(ref: "sca:2", name: "Once")],
                      album: nil, durationMs: 1, coverURL: nil, url: nil, explicit: false, available: true)
        let refs = TasteShades.releaseRefs(saved: [(ref: "sca:9", name: "Tired")], tracks: [t], allow: ["big"], block: [], limit: 10)
        XCTAssertEqual(refs, ["sca:9", "sca:1"])
        XCTAssertEqual(TasteShades.releaseRefs(saved: [(ref: "sca:9", name: "Tired")], tracks: [t], allow: ["big"],
                                               block: ["tired", "big"], limit: 10), [])
    }
}
