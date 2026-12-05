import XCTest
@testable import Sonar

/// Сетка компактного вида (IOS_COMPACT Э3): шкала как у ПК, и переведённые на неё файлы не возвращаются к числам.
final class TokensTests: XCTestCase {
    /// Файлы, уже переведённые на `TypeScale`; список растёт по этапам (Э3 → Э8).
    static let converted = [
        "DesignSystem/Tokens.swift",
        "DesignSystem/Components/TrackRow.swift",
        "Features/Home/HomeView.swift",
        "Features/Library/LibraryView.swift",
        "Features/Search/SearchView.swift",
        "Features/Player/MiniPlayer.swift",
        "DesignSystem/Components/SettingsKit.swift",
        "Features/Settings/Player/PlayerSettingsKit.swift",
        "Features/Settings/Look/LookComponents.swift",
        "Features/Settings/CookieLoginSheet.swift",
        "Features/Settings/Look/AppIconSettingsView.swift",
        "Features/Settings/Look/LookSettingsView.swift",
        "Features/Settings/Player/ArtistTasteChips.swift",
        "Features/Settings/Player/GesturesSettingsView.swift",
        "Features/Settings/ServiceCheckCard.swift",
        "Features/Settings/SettingsSearchViews.swift",
        "Features/Settings/SoundCloudRelogin.swift",
        "Features/Settings/System/ApiKeyView.swift",
        "Features/Settings/YouTubeLoginSheet.swift",
        "Features/Player/SetBuilderSheet.swift",
        "Features/Settings/Player/HeadphonesSheet.swift",
        "Features/Community/CommunityScreen.swift",
        "Features/Community/GroupChatScreen.swift",
    ]

    func testScaleMatchesDesktop() {
        XCTAssertEqual([Sp.s1, Sp.s2, Sp.s3, Sp.s4, Sp.s5, Sp.s6, Sp.s7, Sp.s8], [4, 8, 12, 16, 24, 32, 48, 64])
        XCTAssertEqual([Ctl.s, Ctl.m, Ctl.l], [32, 40, 48])
        XCTAssertEqual(TypeScale.allCases.map(\.size), [28, 24, 20, 16, 14, 12])
        XCTAssertEqual(Sp.gutter, 20)
    }

    func testConvertedFilesUseTypeScale() throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("Sonar")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: root.path), "нет исходников рядом с тестами")
        var offenders: [String] = []
        for name in Self.converted {
            let text = try String(contentsOf: root.appendingPathComponent(name), encoding: .utf8)
            for (index, line) in text.components(separatedBy: .newlines).enumerated() where line.contains(".font(.system(size:") {
                offenders.append("\(name):\(index + 1)")
            }
        }
        XCTAssertEqual(offenders, [], "в переведённых файлах — только TypeScale (.sonarFont)")
    }

    func testCascadeOnlyForFirstRows() {
        XCTAssertTrue(Cascade.animates(0))
        XCTAssertTrue(Cascade.animates(Cascade.limit - 1))
        XCTAssertFalse(Cascade.animates(Cascade.limit), "дальше восьмого элемента — без каскада")
        XCTAssertLessThanOrEqual(Double(Cascade.limit - 1) * Cascade.step, 0.15, "разброс задержек каскада — не больше 150 мс")
    }
}
