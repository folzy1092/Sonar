import Foundation
import XCTest
@testable import Sonar

@MainActor
final class SettingsProfileInboxTests: XCTestCase {
    final class Session {
        var user: String? = "A"
        var epoch = 0
        var base = URL(string: "https://one.example.invalid/api")
        var owner: SettingsProfileInbox.Owner { .init(userID: user, base: base, epoch: epoch) }
        func enter(_ next: String?) { user = next; epoch += 1 }
    }

    private func testFile() throws -> URL {
        let path = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".sonarprefs")
        try Data("v1.ios.animations=off\n".utf8).write(to: path)
        return path
    }

    func testCancelledV2ReadDoesNotPresentPreview() async throws {
        let session = Session(), router = Router()
        let inbox = SettingsProfileInbox { session.owner }
        let url = try testFile()
        defer { try? FileManager.default.removeItem(at: url) }
        try Data(#"["sonarprefs",2,"ios",[["appearance.mode","light"]]]"#.utf8).write(to: url)
        let reading = try XCTUnwrap(inbox.read(url, for: inbox.begin(), router: router))
        reading.cancel()
        await reading.value
        XCTAssertNil(inbox.review)
        await inbox.read(url, for: inbox.begin(), router: router)?.value
        XCTAssertEqual(inbox.review?.profile.local?["appearance.mode"], .string("light"))
    }

    func testV2PreviewAndResetStayWithOwnerAcrossReloginAndRestart() async throws {
        let session = Session(), router = Router()
        let inbox = SettingsProfileInbox { session.owner }
        let suite = "profile-owners-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let store = SettingsStore(storage: defaults, owner: { session.user ?? "guest" })
        let url = try testFile()
        defer { try? FileManager.default.removeItem(at: url) }
        let light = Data(#"["sonarprefs",2,"ios",[["appearance.mode","light"]]]"#.utf8)
        let dark = Data(#"["sonarprefs",2,"ios",[["appearance.mode","dark"]]]"#.utf8)
        store.set("appearance.mode", .string("system"), fromSync: true)
        store.apply(try XCTUnwrap(SettingsProfile(file: light)))
        try dark.write(to: url)
        await inbox.read(url, for: inbox.begin(), router: router)?.value
        let preview = try XCTUnwrap(inbox.review)
        XCTAssertEqual(store.string("appearance.mode"), "light")

        session.enter("B")
        XCTAssertFalse(inbox.apply(preview, to: store))
        XCTAssertFalse(store.hasLocalProfile)
        store.apply(try XCTUnwrap(SettingsProfile(file: dark)))
        session.enter("A")
        XCTAssertFalse(inbox.apply(preview, to: store))
        XCTAssertEqual(store.string("appearance.mode"), "light")
        store.clearProfile()
        XCTAssertEqual(store.string("appearance.mode"), "system")

        let reopened = SettingsStore(storage: defaults, owner: { session.user ?? "guest" })
        XCTAssertFalse(reopened.hasLocalProfile)
        session.enter("B")
        XCTAssertEqual(reopened.string("appearance.mode"), "dark")
        session.enter("A")
        XCTAssertEqual(reopened.string("appearance.mode"), "system")
    }

    func testChooserDoesNotBorrowAccountAtDismissalOrAfterRelogin() async throws {
        let session = Session(), router = Router()
        let inbox = SettingsProfileInbox { session.owner }
        let url = try testFile()
        defer { try? FileManager.default.removeItem(at: url) }
        let picker = inbox.begin()
        session.enter("B")
        XCTAssertNil(inbox.read(url, for: picker, router: router))
        session.enter("A")
        XCTAssertNil(inbox.read(url, for: picker, router: router))
        XCTAssertNil(inbox.review)
        let newPicker = inbox.begin()
        await inbox.read(url, for: newPicker, router: router)?.value
        XCTAssertEqual(inbox.review?.profile.values[.animations], "off")
    }

    func testDeepLinkSupersedesDismissalAndLateRead() async throws {
        let session = Session(), router = Router()
        let inbox = SettingsProfileInbox { session.owner }
        let file = try testFile()
        defer { try? FileManager.default.removeItem(at: file) }
        let picker = inbox.begin()
        let reading = inbox.read(file, for: picker, router: router)
        let link = try XCTUnwrap(URL(string: "sonar://settings/v1.ios.lyricsSize=XL"))
        XCTAssertTrue(inbox.handle(link, router: router))
        XCTAssertNil(inbox.read(file, for: picker, router: router))
        await reading?.value
        XCTAssertEqual(inbox.review?.profile.values, [.lyricsSize: "XL"])
    }

    func testPreviewCannotWriteAfterAccountABAOrServerChange() throws {
        let session = Session(), router = Router()
        let inbox = SettingsProfileInbox { session.owner }
        let suite = "settings-profile-inbox-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let store = SettingsStore(storage: defaults)
        store.set("appearance.animations", .bool(true))
        let link = try XCTUnwrap(URL(string: "sonar://settings/v1.ios.animations=off"))
        XCTAssertTrue(inbox.handle(link, router: router))
        let original = try XCTUnwrap(inbox.review)
        session.enter("B"); session.enter("A")
        XCTAssertFalse(inbox.apply(original, to: store))
        XCTAssertTrue(store.bool("appearance.animations"))
        XCTAssertTrue(inbox.handle(link, router: router))
        let second = try XCTUnwrap(inbox.review)
        session.base = URL(string: "https://two.example.invalid/api")
        XCTAssertFalse(inbox.apply(second, to: store))
        inbox.clearIfStale()
        XCTAssertNil(inbox.review)
        XCTAssertTrue(inbox.handle(link, router: router))
        let fresh = try XCTUnwrap(inbox.review)
        inbox.clearIfStale() // delayed SwiftUI observation must not discard a newer valid review
        XCTAssertTrue(inbox.apply(fresh, to: store))
        XCTAssertFalse(store.bool("appearance.animations"))
        XCTAssertFalse(inbox.apply(fresh, to: store))
    }
}
