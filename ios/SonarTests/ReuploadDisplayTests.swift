import XCTest
@testable import Sonar

/// Показ перезаливов — те же случаи, что тесты `windows/src-tauri/src/lyrics/display.rs` (docs/TITLE_SPLIT.md «Показ»).
final class ReuploadDisplayTests: XCTestCase {
    private func rules(_ json: String) -> LyricsRuleSet {
        LyricsRuleSet.parse(json) ?? LyricsRuleSet()
    }

    func testDashReuploadShowsRealArtist() {
        let v = ReuploadDisplay.view(rules: LyricsRuleSet(), ref: "sc:1", artist: "juchen", title: "gothviolence – не могу уснуть")
        XCTAssertEqual(v, ReuploadView(title: "не могу уснуть", artist: "gothviolence"))
    }

    func testNotAReuploadStays() {
        let r = LyricsRuleSet()
        XCTAssertNil(ReuploadDisplay.view(rules: r, ref: "sc:1", artist: "x", title: "no separator"))
        XCTAssertNil(ReuploadDisplay.view(rules: r, ref: "sc:1", artist: "Alex G", title: "east coast - alex g"), "свой артист — не перезалив")
        XCTAssertNil(ReuploadDisplay.view(rules: r, ref: "sc:1", artist: "Some Band", title: "Creep - Live"), "хвост-метка")
    }

    func testOnlyOpenUploadServices() {
        let r = LyricsRuleSet()
        XCTAssertNil(ReuploadDisplay.view(rules: r, ref: "ym:1", artist: "juchen", title: "gothviolence - не могу уснуть"))
        XCTAssertNotNil(ReuploadDisplay.view(rules: r, ref: "yt:abc", artist: "juchen", title: "gothviolence - не могу уснуть"))
    }

    func testVersionTailStaysInTitle() {
        let r = LyricsRuleSet()
        XCTAssertEqual(ReuploadDisplay.view(rules: r, ref: "sc:5", artist: "Kygo", title: "Ed Sheeran - I See Fire (Kygo Remix)"),
                       ReuploadView(title: "I See Fire (Kygo Remix)", artist: "Ed Sheeran"))
        XCTAssertEqual(ReuploadDisplay.view(rules: r, ref: "sc:6", artist: "juchen", title: "gothviolence - не могу уснуть [sped up]")?.title,
                       "не могу уснуть [sped up]")
        // мусорная скобка не версия — срезается, как в поиске
        XCTAssertEqual(ReuploadDisplay.view(rules: r, ref: "sc:7", artist: "juchen", title: "gothviolence - не могу уснуть (official video)")?.title,
                       "не могу уснуть")
    }

    func testManualPairWithDisplayWins() {
        let r = rules(#"""
        {"pairs":{"sc:2":{"artist":"cowboyclicker","title":"doesnt matter","display":true},
                  "sc:3":{"artist":"cowboyclicker","title":"fall"}}}
        """#)
        XCTAssertEqual(ReuploadDisplay.view(rules: r, ref: "sc:2", artist: "Kleyy", title: "doesnt matter (sped up)"),
                       ReuploadView(title: "doesnt matter", artist: "cowboyclicker"))
        // пара без `display` — только для поиска текста, показ — по разбору
        XCTAssertNil(ReuploadDisplay.view(rules: r, ref: "sc:3", artist: "Kleyy", title: "fall"))
        // пара совпала с исходным — показывать нечего
        let same = rules(#"{"pairs":{"sc:4":{"artist":"A","title":"B","display":true}}}"#)
        XCTAssertNil(ReuploadDisplay.view(rules: same, ref: "sc:4", artist: "a", title: "b"))
    }

    private static let vzk = (artist: "vzk1ll", title: "mesto smerti - heavy heart")

    func testListedAuthorShownAsIs() {
        let (artist, title) = Self.vzk
        let r = rules(#"{"authors":["VZK1LL"]}"#)
        XCTAssertNil(ReuploadDisplay.view(rules: r, ref: "sc:9", artist: artist, title: title))
        // без списка — перезалив, как раньше
        XCTAssertEqual(ReuploadDisplay.view(rules: LyricsRuleSet(), ref: "sc:9", artist: artist, title: title),
                       ReuploadView(title: "heavy heart", artist: "mesto smerti"))
        // пустой список — то же
        XCTAssertNotNil(ReuploadDisplay.view(rules: rules(#"{"authors":[]}"#), ref: "sc:9", artist: artist, title: title))
        // другой загрузивший — не автор
        XCTAssertNotNil(ReuploadDisplay.view(rules: r, ref: "sc:9", artist: "juchen", title: title))
    }

    func testManualPairBeatsAuthors() {
        let (artist, title) = Self.vzk
        let r = rules(#"{"authors":["vzk1ll"],"pairs":{"sc:9":{"artist":"mesto smerti","title":"heavy heart","display":true}}}"#)
        XCTAssertEqual(ReuploadDisplay.view(rules: r, ref: "sc:9", artist: artist, title: title),
                       ReuploadView(title: "heavy heart", artist: "mesto smerti"))
        // пара без `display` — список авторов остаётся в силе
        let plain = rules(#"{"authors":["vzk1ll"],"pairs":{"sc:9":{"artist":"mesto smerti","title":"heavy heart"}}}"#)
        XCTAssertNil(ReuploadDisplay.view(rules: plain, ref: "sc:9", artist: artist, title: title))
    }

    func testAuthorsCompareLikeReuploaders() throws {
        let r = try XCTUnwrap(LyricsRuleSet.parse(#"{"authors":["vzk1ll","  Onda  Andar ☆","Ёжик"]}"#))
        XCTAssertTrue(r.isAuthor("VZK1LL"))
        XCTAssertTrue(r.isAuthor("onda andar"))
        XCTAssertTrue(r.isAuthor("ежик"))
        XCTAssertFalse(r.isAuthor("juchen"))
        XCTAssertFalse(r.isAuthor(""))
        XCTAssertFalse(LyricsRuleSet().isAuthor("vzk1ll"), "по умолчанию список пуст")
        let old = try XCTUnwrap(LyricsRuleSet.parse("{}"))
        XCTAssertFalse(old.isAuthor("vzk1ll"), "старый файл без поля разбирается")
    }
}
