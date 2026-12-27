import XCTest
@testable import Sonar

/// ЛС с сервером — разбор ответа, клиентский id, замена по id (как ПК `dm-live.test.ts`).
final class DMLiveTests: XCTestCase {
    private actor Responses {
        var bodies: [Data] = []
        func receive(_ request: URLRequest) throws -> (Data, Int) {
            bodies.append(request.httpBody ?? Data())
            switch bodies.count {
            case 1: throw URLError(.timedOut)
            case 2: return (Data(#"{"error":{"code":"busy","message":"Позже"}}"#.utf8), 503)
            default: throw CancellationError()
            }
        }
    }

    @MainActor
    func testTimeoutBusyAndCancelDoNotRetryOrLoseAttachment() async throws {
        let server = Responses()
        let client = APIClient(base: try XCTUnwrap(URL(string: "https://fixture.invalid/api"))) { req in
            try await server.receive(req)
        }
        let draft = MessageDraft()
        draft.text = "Песня"
        draft.track = Track(ref: "sc:1", title: "T", artist: "A", artists: [], album: nil, durationMs: 1000,
                            coverURL: nil, url: nil, explicit: false, available: true, plays: nil, tags: nil)
        for step in 1...3 {
            let request = try XCTUnwrap(draft.begin())
            do {
                _ = try await DMStore.post(request, path: "t_test", replyTo: nil, client: client)
                XCTFail("Неожиданный успех")
            } catch is CancellationError {
                XCTAssertEqual(step, 3)
            } catch let error as APIError {
                XCTAssertEqual(error.status, step == 1 ? 0 : 503)
            }
            draft.finish(request, sent: false)
            XCTAssertEqual(draft.text, "Песня")
            XCTAssertEqual(draft.track?.ref, "sc:1")
            let bodies = await server.bodies
            XCTAssertEqual(bodies.count, step)
            let objects = try bodies.map { try XCTUnwrap(JSONSerialization.jsonObject(with: $0) as? NSDictionary) }
            XCTAssertTrue(objects.allSatisfy { $0 == objects.first })
            XCTAssertEqual(objects.first?["id"] as? String, request.id)
        }
    }

    @MainActor
    func testConversationDraftSurvivesNavigationOnlyWithinOneSession() throws {
        let store = ConversationDrafts()
        let session = AccountStore.SessionStamp(epoch: 1, serverRevision: 1, base: nil, enabled: true)
        let first = store.draft(.direct("a"), owner: "1", session: session)
        first.text = "Вчера"
        let request = try XCTUnwrap(first.begin())
        XCTAssertEqual(store.draft(.group("a"), owner: "1", session: session).text, "")
        XCTAssertEqual(store.draft(.direct("b"), owner: "1", session: session).text, "")
        let back = store.draft(.direct("a"), owner: "1", session: session)
        XCTAssertTrue(back === first)
        first.finish(request, sent: false)
        let retry = try XCTUnwrap(back.begin())
        XCTAssertEqual(retry.id, request.id)
        back.text = "Сегодня"
        first.finish(retry, sent: true)
        XCTAssertEqual(back.text, "Сегодня")
        let next = AccountStore.SessionStamp(epoch: 2, serverRevision: 1, base: nil, enabled: true)
        XCTAssertEqual(store.draft(.direct("a"), owner: "1", session: next).text, "")
        XCTAssertEqual(store.draft(.direct("a"), owner: "2", session: next).text, "")
        XCTAssertEqual(store.draft(.direct("a"), owner: "1", session: session).text, "")
    }

    func testEqualTextRetypedAfterSubmissionSurvives() throws {
        for next in ["Привет", "Привет "] {
            let draft = MessageDraft()
            draft.text = "Привет"
            let sent = try XCTUnwrap(draft.begin())
            draft.text = ""
            draft.text = next
            draft.finish(sent, sent: true)
            XCTAssertEqual(draft.text, next)
            XCTAssertNotEqual(try XCTUnwrap(draft.begin()).id, sent.id)
        }
    }

    func testManualRetryUsesSameIDAndProtectsNewText() throws {
        let draft = MessageDraft()
        draft.text = "Привет"
        let first = try XCTUnwrap(draft.begin())
        XCTAssertNil(draft.begin())
        draft.finish(first, sent: false)
        XCTAssertEqual(draft.text, "Привет")
        let second = try XCTUnwrap(draft.begin())
        XCTAssertEqual(second, first)
        draft.text = "Новое"
        draft.finish(second, sent: true)
        XCTAssertEqual(draft.text, "Новое")
        let next = try XCTUnwrap(draft.begin())
        XCTAssertNotEqual(next.id, first.id)
        draft.finish(next, sent: false)
        draft.text = "Исправлено"
        let edited = try XCTUnwrap(draft.begin())
        XCTAssertNotEqual(edited.id, next.id)
        draft.finish(edited, sent: true)
        XCTAssertTrue(draft.text.isEmpty)
        draft.text = "Исправлено"
        XCTAssertNotEqual(draft.begin()?.id, edited.id)
    }

    func testDecodeServerMessage() throws {
        let json = #"{"id":"m_abcdef","thread_id":"t_1","from":"mira","text":"лови","attachments":[{"kind":"track","ref":"sc:1","title":"zombie","artist":"A","cover_url":null},{"kind":"junk"}],"reply_to":null,"sent_at":5,"edited_at":null,"deleted":false}"#
        let m = try JSONDecoder().decode(DMWireMessage.self, from: Data(json.utf8)).model
        XCTAssertEqual(m.threadID, "t_1")
        XCTAssertEqual(m.attachments, [.track(ref: "sc:1", title: "zombie", artist: "A", coverURL: nil)])
    }

    func testClientIDAndUpsert() {
        let id = DMWire.clientID()
        XCTAssertTrue(id.hasPrefix("m_"))
        XCTAssertEqual(id.count, 22)
        let a = DMMessage(id: "m_1", threadID: "t", from: "me", text: "раз", replyTo: nil, sentAt: 1, editedAt: nil)
        var b = a
        b.text = "правка"
        XCTAssertEqual(DMWire.upsert([a], b).map(\.text), ["правка"])
        XCTAssertEqual(DMWire.upsert([a], DMMessage(id: "m_2", threadID: "t", from: "me", text: "два", replyTo: nil, sentAt: 2, editedAt: nil)).count, 2)
    }

    func testAttachmentRoundTrip() {
        let room = DMAttachment.room(roomID: "r1", host: "mira", title: "Вечер")
        XCTAssertEqual(DMWire.attachment(DMWire.wire(room)), room)
        let pl = DMAttachment.playlist(id: "pl_1", title: "Микс", count: 3, coverURL: nil)
        XCTAssertEqual(DMWire.attachment(DMWire.wire(pl)), pl)
    }
}
