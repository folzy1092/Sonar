import XCTest
@testable import Sonar

/// ЛС с сервером — разбор ответа, клиентский id, замена по id (как ПК `dm-live.test.ts`).
final class DMLiveTests: XCTestCase {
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
