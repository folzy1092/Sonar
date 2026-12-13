import SwiftUI
import XCTest
@testable import Sonar

/// Цвет профиля из оформления на ПК: известные id — цвет, пустое и неизвестное — nil (цвет темы).
final class ProfileLookTests: XCTestCase {
    func testKnownColorsResolve() {
        for id in ["red", "orange", "yellow", "lime", "green", "teal", "blue", "violet", "pink", "white"] {
            XCTAssertNotNil(ProfileLook.color(id), id)
        }
    }

    func testEmptyAndUnknownFallBackToTheme() {
        XCTAssertNil(ProfileLook.color(""))
        XCTAssertNil(ProfileLook.color("magenta"))
    }
}
