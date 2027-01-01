import XCTest
@testable import Sonar

/// «Скачать обложку» (docs/COVER_SAVE.md): те же случаи, что `windows/src/lib/cover-save.test.ts`.
final class CoverSaveTests: XCTestCase {
    func testSoundCloudOriginal() {
        XCTAssertEqual(CoverSave.candidates("https://i1.sndcdn.com/artworks-abc-t500x500.jpg"),
                       ["https://i1.sndcdn.com/artworks-abc-original.jpg", "https://i1.sndcdn.com/artworks-abc-t500x500.jpg"])
        XCTAssertEqual(CoverSave.candidates("https://i1.sndcdn.com/avatars-xyz-large.jpg").first,
                       "https://i1.sndcdn.com/avatars-xyz-original.jpg")
    }

    func testYandexBiggestSize() {
        XCTAssertEqual(CoverSave.candidates("https://avatars.yandex.net/get-music-content/1/a.b/400x400").first,
                       "https://avatars.yandex.net/get-music-content/1/a.b/1000x1000")
        XCTAssertEqual(CoverSave.candidates("https://avatars.yandex.net/get-music-content/1/a.b/%%").first,
                       "https://avatars.yandex.net/get-music-content/1/a.b/1000x1000")
    }

    func testYouTubeAndSpotify() {
        XCTAssertEqual(CoverSave.candidates("https://lh3.googleusercontent.com/abc=w120-h120-l90-rj").first,
                       "https://lh3.googleusercontent.com/abc=w1200-h1200-l90-rj")
        XCTAssertEqual(CoverSave.candidates("https://i.ytimg.com/vi/ID/hqdefault.jpg").first, "https://i.ytimg.com/vi/ID/maxresdefault.jpg")
        XCTAssertEqual(CoverSave.candidates("https://i.scdn.co/image/ab67616d00001e02ffff").first, "https://i.scdn.co/image/ab67616d0000b273ffff")
        XCTAssertEqual(CoverSave.candidates("https://i.scdn.co/image/ab67616100005174eeee").first, "https://i.scdn.co/image/ab6761610000e5ebeeee")
    }

    func testPlainOrMissing() {
        XCTAssertEqual(CoverSave.candidates("https://i.scdn.co/image/ab67616d0000b273ffff"), ["https://i.scdn.co/image/ab67616d0000b273ffff"])
        XCTAssertEqual(CoverSave.candidates("https://example.com/a.png"), ["https://example.com/a.png"])
        XCTAssertEqual(CoverSave.candidates("http://example.com/a.png"), [])
        XCTAssertEqual(CoverSave.candidates(nil), [])
    }

    func testPhotoWriteFinalAdmissionRejectsRevokedPermissionWait() {
        let cancelled = PhotoWriteAdmission()
        cancelled.cancel()
        XCTAssertFalse(cancelled.admit(current: true))
        XCTAssertFalse(cancelled.wasAdmitted)
        let staleOwner = PhotoWriteAdmission()
        XCTAssertFalse(staleOwner.admit(current: false))
        XCTAssertFalse(staleOwner.wasAdmitted)
    }

    func testPhotoWriteAdmissionIsSingleUseAtCommit() {
        let gate = PhotoWriteAdmission()
        XCTAssertTrue(gate.admit(current: true))
        XCTAssertTrue(gate.wasAdmitted)
        XCTAssertFalse(gate.admit(current: true))
        gate.cancel()
        XCTAssertFalse(gate.admit(current: true))
    }

    func testImageBytes() {
        XCTAssertTrue(CoverSave.isImage(Data([0xFF, 0xD8, 0xFF, 0xE0])))
        XCTAssertTrue(CoverSave.isImage(Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A])))
        XCTAssertTrue(CoverSave.isImage(Data("RIFF\u{10}\u{0}\u{0}\u{0}WEBPVP8 ".utf8)))
        XCTAssertFalse(CoverSave.isImage(Data("<html>404</html>".utf8)))
        XCTAssertFalse(CoverSave.isImage(Data()))
    }
}
