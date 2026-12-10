import XCTest
@testable import Sonar

/// Название в тосте «Скачиваю «…»»: те же случаи, что `DownloadUiLogicTest` на Android («менять в обоих местах»).
final class TrackSheetStringsTests: XCTestCase {
    func testStripsQuotesAroundWholeTitle() {
        XCTAssertEqual(TrackSheet.unwrapQuotes("«Название»"), "Название")
        XCTAssertEqual(TrackSheet.unwrapQuotes("\"Name\""), "Name")
        XCTAssertEqual(TrackSheet.unwrapQuotes("\u{201E}Name\u{201C}"), "Name")
        XCTAssertEqual(TrackSheet.unwrapQuotes("  \u{201C}Name\u{201D} "), "Name")
    }

    func testKeepsPartialQuotesAndPlainTitles() {
        XCTAssertEqual(TrackSheet.unwrapQuotes("\"Heroes\" (Remastered)"), "\"Heroes\" (Remastered)")
        XCTAssertEqual(TrackSheet.unwrapQuotes("Say \"Hi\""), "Say \"Hi\"")
        XCTAssertEqual(TrackSheet.unwrapQuotes("Плохой"), "Плохой")
        XCTAssertEqual(TrackSheet.unwrapQuotes("\""), "\"")
        XCTAssertEqual(TrackSheet.unwrapQuotes("\"\""), "\"\"")
    }

    func testKeepsTitleWithQuotesInside() {
        XCTAssertEqual(TrackSheet.unwrapQuotes("\"Heroes\" / \"V-2 Schneider\""), "\"Heroes\" / \"V-2 Schneider\"")
    }
}
