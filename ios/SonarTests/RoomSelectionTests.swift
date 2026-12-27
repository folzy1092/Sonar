import XCTest
@testable import Sonar

@MainActor
final class RoomSelectionTests: XCTestCase {
    func testVisibilityRevisionSurvivesToggleAndSyncRemovalAndRejectsUnreadablePreferences() throws {
        let suite = "room-selection-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let settings = SettingsStore(storage: defaults)
        let old = try XCTUnwrap(settings.roomVisibilityRevision)
        settings.set("privacy.room_visible", .string("nobody"))
        settings.set("privacy.room_visible", .string("friends"))
        XCTAssertEqual(settings.roomVisibilityRevision, old + 2)
        settings.set("privacy.room_visible", .string("friends"))
        settings.set("privacy.now_playing", .string("nobody"), fromSync: true)
        settings.remove("privacy.now_playing")
        XCTAssertEqual(settings.roomVisibilityRevision, old + 4)
        settings.set("appearance.animations", false)
        XCTAssertEqual(settings.roomVisibilityRevision, old + 4)
        defaults.set(Data([0xFF]), forKey: "sonar.settings")
        let broken = SettingsStore(storage: defaults)
        XCTAssertNil(broken.roomVisibilityRevision)
        broken.reset()
        XCTAssertNotNil(broken.roomVisibilityRevision)
    }
}
