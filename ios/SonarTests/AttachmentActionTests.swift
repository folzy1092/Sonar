import XCTest
@testable import Sonar

/// Тап по вложению в сообщении (`AttachmentAction`) — те же случаи, что ПК `attachment-action.test.ts`.
final class AttachmentActionTests: XCTestCase {
    func testTrackPlaysByRef() {
        let a = DMAttachment.track(ref: "sc:1", title: "Песня", artist: "Исполнитель", coverURL: nil)
        XCTAssertEqual(AttachmentAction.of(a), .playTrack(ref: "sc:1"))
        XCTAssertTrue(AttachmentAction.of(a).isClickable)
    }

    func testTrackWithoutRefHasNoClick() {
        let a = DMAttachment.track(ref: "", title: "Песня", artist: "Исполнитель", coverURL: nil)
        XCTAssertEqual(AttachmentAction.of(a), .none)
        XCTAssertFalse(AttachmentAction.of(a).isClickable)
    }

    func testPlaylistOpensSharedByCode() {
        let a = DMAttachment.playlist(id: "Ab3dE9x", title: "Вечер", count: 12, coverURL: nil)
        XCTAssertEqual(AttachmentAction.of(a), .openShared(code: "Ab3dE9x"))
    }

    func testPlaylistWithoutCodeHasNoClick() {
        let a = DMAttachment.playlist(id: "", title: "Вечер", count: 12, coverURL: nil)
        XCTAssertEqual(AttachmentAction.of(a), .none)
    }

    func testRoomInviteOpensRoomsScreen() {
        let a = DMAttachment.room(roomID: "r42", host: "ann", title: "Тусовка")
        XCTAssertEqual(AttachmentAction.of(a), .openRoom)
        XCTAssertTrue(AttachmentAction.of(a).isClickable)
    }

    func testRoomInviteOpensRoomsScreenEvenWithoutTitle() {
        let a = DMAttachment.room(roomID: "", host: "", title: "")
        XCTAssertEqual(AttachmentAction.of(a), .openRoom)
    }
}
