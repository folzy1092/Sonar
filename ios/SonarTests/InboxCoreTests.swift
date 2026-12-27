import XCTest
@testable import Sonar

// Реакции и предложения друзей (docs/PACK_2.md §12–§13) — порт `windows/src/lib/inbox-core.test.ts`, те же случаи.

final class InboxCoreTests: XCTestCase {
    private let now: Int64 = 1_800_000_000_000
    private let card = InboxCard(ref: "ym:1", title: "Трек", artist: "Артист", coverURL: nil, durationMs: 1000)

    private func item(_ id: String = "i_1", kind: String = "suggestion", noTrack: Bool = false, emoji: String? = nil,
                      answer: String? = nil, created: Int64? = nil, updated: Int64? = nil) -> InboxItem {
        let c = created ?? now - 1000
        return InboxItem(id: id, kind: kind, from: .init(username: "kostya", displayName: "Костя"),
                         track: noTrack ? nil : card, emoji: emoji, answer: answer, createdAt: c, updatedAt: updated ?? c)
    }

    func testMergeKeepsFresherVersionNewestFirst() {
        let old = [item("a", answer: "next", updated: now), item("b", created: now - 5000)]
        let fresh = [item("a", updated: now - 10), item("c", created: now)]
        let out = InboxCore.merge(old, fresh)
        XCTAssertEqual(out.map(\.id), ["c", "a", "b"])
        XCTAssertEqual(out.first { $0.id == "a" }?.answer, "next")
    }

    func testEventsKeepDeletedTrackAndReadingDoesNotAnswer() {
        var r = item("r", kind: "reaction", noTrack: true)
        var s = item("s")
        r.readAt = now
        s.readAt = now
        XCTAssertEqual(InboxCore.events([r, s], kind: "reaction", now: now), [r])
        XCTAssertEqual(InboxCore.newReactions([], [r]), [])
        XCTAssertEqual(InboxCore.pending([r, s], now: now), [s])
    }

    func testCursorIsMaxUpdatedAt() {
        XCTAssertEqual(InboxCore.cursor([]), 0)
        XCTAssertEqual(InboxCore.cursor([item(updated: 5), item(updated: 9)]), 9)
    }

    func testRecentDropsOldAndTrackless() {
        let list = [item("old", created: now - InboxCore.keepMs), item("none", noTrack: true), item("ok")]
        XCTAssertEqual(InboxCore.recent(list, now: now).map(\.id), ["ok"])
    }

    func testPendingOnlyUnansweredSuggestionsOldestFirst() {
        let list = [
            item("new", created: now - 10),
            item("first", created: now - 100),
            item("done", answer: "queue"),
            item("react", kind: "reaction", emoji: "🔥"),
        ]
        XCTAssertEqual(InboxCore.pending(list, now: now).map(\.id), ["first", "new"])
    }

    func testCanReactOncePer30Seconds() {
        XCTAssertTrue(InboxCore.canReact(nil, now: now))
        XCTAssertFalse(InboxCore.canReact(now - InboxCore.reactGapMs + 1, now: now))
        XCTAssertTrue(InboxCore.canReact(now - InboxCore.reactGapMs, now: now))
    }

    func testNewReactionsOnlyUnseen() {
        let old = [item("a", kind: "reaction", emoji: "🔥")]
        let fresh = [item("a", kind: "reaction", emoji: "🔥"), item("b", kind: "reaction", emoji: "👀"), item("c")]
        XCTAssertEqual(InboxCore.newReactions(old, fresh).map(\.id), ["b"])
    }

    func testReactionText() {
        XCTAssertEqual(InboxCore.reactionText(item(kind: "reaction", emoji: "🔥")), "Костя 🔥 «Трек»")
    }

    func testDecodesServerItem() throws {
        let json = #"{"id":"i_9","kind":"reaction","from":{"username":"kostya","display_name":""},"#
            + #""track":{"ref":"sc:1","title":"T","artist":"A","cover_url":null,"duration_ms":null},"#
            + #""emoji":"👀","answer":null,"created_at":1,"updated_at":2}"#
        let i = try JSONDecoder().decode(InboxItem.self, from: Data(json.utf8))
        XCTAssertEqual(i.name, "kostya")
        XCTAssertNil(i.track?.durationMs)
        XCTAssertEqual(i.updatedAt, 2)
    }
}
