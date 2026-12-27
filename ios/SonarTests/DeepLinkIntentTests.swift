import Foundation
import XCTest
@testable import Sonar

final class DeepLinkIntentTests: XCTestCase {
    typealias State = PendingDeepLink.State

    private func state(_ user: String? = "A", epoch: Int = 4, revision: UInt64 = 3,
                       checking: Bool = false, permitted: Bool = true,
                       server: Bool = false, login: Bool = false,
                       offline: UInt64 = 2, intent: Int = 1) -> State {
        .init(user: user, stamp: .init(epoch: epoch, serverRevision: revision,
                                     base: URL(string: "https://example.invalid"), enabled: true),
              checkingServer: server, needsLogin: login, permitted: permitted,
              checkingAccess: checking, offlineRevision: offline, intent: intent)
    }

    func testColdAndWarmLaunchOpenEachKindOnce() throws {
        let moment = try XCTUnwrap(TrackMoment(ref: "sc:42", at: 62500, duration: 180000))
        let examples: [(String, DeepLink)] = [
            ("sonar://track/ym%3A7", .track("ym:7")),
            ("sonar://album/ymalb%3a8", .album("ymalb:8")),
            ("sonar://album/scalb:123", .album("scalb:123")),
            ("sonar://album/ytalb:MPRE_123-45", .album("ytalb:MPRE_123-45")),
            ("sonar://album/spalb:0123456789ABCDEFGHIJKL", .album("spalb:0123456789ABCDEFGHIJKL")),
            ("sonar://user/@Sonar.1", .user("@Sonar.1")),
            ("sonar://playlist/Ab3Cd45", .playlist("Ab3Cd45")),
            ("https://try-sonar.ru/p/Ab3Cd45", .playlist("Ab3Cd45")),
            ("https://try-sonar.ru/de/p/Ab3Cd45?source=site", .playlist("Ab3Cd45")),
            (moment.link, .moment(moment)),
            ("sonar://track/sc%3A42?at=62500&duration=180000", .moment(moment))
        ]
        for (raw, expected) in examples {
            let url = try XCTUnwrap(URL(string: raw))
            XCTAssertEqual(DeepLink(url), expected)
            var warm = PendingDeepLink(url: url, state: state())
            XCTAssertEqual(warm.resolve(state()), .open(url))
            XCTAssertEqual(warm.resolve(state()), .discard)
            let checking = state(checking: true, permitted: false)
            var cold = PendingDeepLink(url: url, state: checking)
            XCTAssertEqual(cold.resolve(checking), .wait)
            XCTAssertEqual(cold.resolve(state()), .open(url))
            XCTAssertEqual(cold.resolve(state()), .discard)
        }
    }

    func testMalformedLinksDoNotDegradeToOrdinaryTracks() throws {
        for url in ["https://example.invalid/p/Ab3Cd45", "https://try-sonar.ru/p/X", "https://try-sonar.ru/p/Ab3Cd45/more"] {
            XCTAssertNil(DeepLink(try XCTUnwrap(URL(string: url))), url)
        }
        let invalid = ["album/sc:1", "album/scalb:1/extra", "album/scalb:1?q", "album/vkalb:7", "album/ymalb:-1", "album/ym:album:-1", "album/ym-album:7/extra",
                       "album/spalb:short", "album/ytalb:A%2FB", "album/ytalb:", "user/foo/bar", "user/a",
                       "user/abc?query", "user/abc#extra", "someone@user/name", "track/sc:42?at=1",
                       "track/sc:42?at=2&duration=2", "track/sc:42?at=2&duration=9&at=1",
                       "track/sc:42?at=1&duration=2147483648", "track/sc:42?at=1.2&duration=5",
                       "track/sc:42?at=-1&duration=4", "track/sc:42?at=3&duration=8#foo"]
        for suffix in invalid { XCTAssertNil(DeepLink(try XCTUnwrap(URL(string: "sonar://" + suffix))), suffix) }
    }

    func testOnlyLastLinkAfterFirstSignInNeedsCurrentConfirmation() throws {
        let url = try XCTUnwrap(URL(string: "sonar://track/sc:12"))
        let first = state(nil, server: true)
        var pending = PendingDeepLink(url: url, state: first)
        XCTAssertEqual(pending.resolve(first), .wait)
        XCTAssertEqual(pending.resolve(state(nil, login: true)), .wait)
        XCTAssertEqual(pending.resolve(state(epoch: 5, permitted: false)), .wait)
        XCTAssertEqual(pending.resolve(state(epoch: 5, checking: true, permitted: false)), .wait)
        let owner = state(epoch: 5)
        XCTAssertEqual(pending.resolve(owner), .confirm)
        let replaced = pending.id
        let newer = try XCTUnwrap(URL(string: "sonar://user/name"))
        pending = PendingDeepLink(url: newer, state: first)
        XCTAssertEqual(pending.resolve(owner, confirming: replaced), .confirm)
        XCTAssertEqual(pending.resolve(owner, confirming: pending.id), .open(newer))
        XCTAssertEqual(pending.resolve(owner, confirming: pending.id), .discard)
    }

    func testRejectsOldOwnerServerModeAndNewPlaybackIntent() throws {
        let url = try XCTUnwrap(URL(string: "sonar://track/sc:12"))
        for change in [state("B"), state(epoch: 6), state(revision: 4), state(offline: 3),
                       state(intent: 2), state(nil, login: true), state(permitted: false)] {
            var pending = PendingDeepLink(url: url, state: state())
            XCTAssertEqual(pending.resolve(change), .discard)
            XCTAssertEqual(pending.resolve(state()), .discard)
        }
        for change in [state("B", epoch: 5), state(epoch: 7), state(nil, epoch: 6)] {
            var pending = PendingDeepLink(url: url, state: state(nil, login: true))
            XCTAssertEqual(pending.resolve(state(epoch: 5)), .confirm)
            XCTAssertEqual(pending.resolve(change, confirming: pending.id), .discard)
        }
    }
}
