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

extension InboxCoreTests {
    @MainActor
    func testResolveUnavailableDoesNotAnswerAndManualRetryUsesRealTrack() async throws {
        for action in [InboxAnswer.next, .queue] {
            let event = item()
            var live = event
            var ack = event
            ack.answer = action.rawValue
            var posts = 0, enqueued: [String] = []
            var unavailable = card.track
            unavailable.available = false
            var wrong = card.track
            wrong.ref = "ym:other"
            var real = card.track
            real.title = "Проверенная запись"
            for result in [nil, unavailable, wrong, real] {
                do {
                    try await InboxDelivery.answer(event, action, current: { live }, resolve: { _ in result },
                                                   post: { posts += 1; return (ack, false) }, accept: { live = $0 },
                                                   enqueue: { row, next in
                                                       XCTAssertEqual(next, action == .next)
                                                       enqueued.append(row.title)
                                                   })
                    XCTAssertEqual(result, real)
                } catch InboxDelivery.Failure.unavailable {
                    XCTAssertNil(live.answer)
                    XCTAssertTrue(enqueued.isEmpty)
                    XCTAssertEqual(posts, 0)
                }
            }
            XCTAssertEqual(posts, 1)
            XCTAssertEqual(enqueued, [real.title])
            XCTAssertEqual(live.answer, action.rawValue)
        }
    }

    @MainActor
    func testStaleAccountLateResolutionAndMismatchedAnswerCannotEnqueue() async throws {
        let event = item()
        for trial in 0..<8 {
            var live: InboxItem? = event
            var response = event
            response.answer = "queue"
            var posted = false, accepted = false
            if trial == 0 { live?.from.username = "other" }
            if trial == 1 { live?.track?.ref = "other" }
            if trial == 5 { response.id = "other" }
            if trial == 6 { response.answer = "next" }
            do {
                try await InboxDelivery.answer(event, .queue, current: { live }, resolve: { _ in
                    if trial == 2 { live = nil }
                    if trial == 3 { live?.answer = "no" }
                    return self.card.track
                }, post: {
                    posted = true
                    if trial == 4 { live = nil }
                    return (response, trial == 7)
                }, accept: { _ in accepted = true }, enqueue: { _, _ in XCTFail("Повтор или старый ответ") })
            } catch InboxDelivery.Failure.unexpected {
                XCTAssertTrue(trial == 5 || trial == 6)
            }
            XCTAssertEqual(posted, trial >= 4)
            XCTAssertEqual(accepted, trial == 7)
        }
    }

    @MainActor
    func testDeclineWithoutCatalogAndReadAtDuringCheck() async throws {
        for action in [InboxAnswer.no, .next] {
            let event = item()
            var live = event
            var accepted = false, enqueued = false
            try await InboxDelivery.answer(event, action, current: { live }, resolve: { _ in
                XCTAssertNotEqual(action, .no)
                live.readAt = self.now
                return self.card.track
            }, post: {
                var saved = live
                saved.answer = action.rawValue
                return (saved, false)
            }, accept: { saved in
                accepted = true
                XCTAssertEqual(saved.readAt, live.readAt)
            }, enqueue: { _, _ in enqueued = true })
            XCTAssertTrue(accepted)
            XCTAssertEqual(enqueued, action == .next)
        }
    }
}
