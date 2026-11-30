import XCTest
@testable import Sonar

/// Музыка итогов: выбор трека №1 и плавность громкости — те же правила, что Windows `lib/recap-music.ts`.
final class RecapMusicTests: XCTestCase {
    private let top = ["sc:1", "ym:2", "sc:3"].map { TrackStat(track: makeTrack($0, "A"), plays: 1, ms: 1) }

    func testPicksFirstTrack() {
        XCTAssertEqual(RecapMusic.pick(top, allowed: { _ in true })?.ref, "sc:1")
    }

    func testSkipsUnavailable() {
        XCTAssertEqual(RecapMusic.pick(top, allowed: { $0.ref != "sc:1" })?.ref, "ym:2")
    }

    func testSkipsAlreadyTried() {
        XCTAssertEqual(RecapMusic.pick(top, allowed: { _ in true }, skip: ["sc:1", "ym:2"])?.ref, "sc:3")
    }

    func testNoneLeftIsNil() {
        XCTAssertNil(RecapMusic.pick(top, allowed: { _ in false }))
        XCTAssertNil(RecapMusic.pick([], allowed: { _ in true }))
    }

    func testFadeEnds() {
        XCTAssertEqual(RecapMusic.fade(0, rising: true), 0)
        XCTAssertEqual(RecapMusic.fade(1, rising: true), 1)
        XCTAssertEqual(RecapMusic.fade(0, rising: false), 1)
        XCTAssertEqual(RecapMusic.fade(1, rising: false), 0)
        XCTAssertEqual(RecapMusic.fade(2, rising: true), 1)
    }
}
