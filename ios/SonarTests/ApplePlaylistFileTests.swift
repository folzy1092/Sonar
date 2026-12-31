import XCTest
@testable import Sonar

final class ApplePlaylistFileTests: XCTestCase {
    func testVKFilePreservesOccurrencesAndDiscardsMediaFields() throws {
        let data = Data(#"{"provider":"vk","title":"List","tracks":[{"id":"-12_34","title":"Song","artist":"Artist","url":"https://example.invalid/audio"},{"id":"-12_34","title":"Song","artist":"Artist"}]}"#.utf8)
        let source = try XCTUnwrap(ApplePlaylistFile.parse(data).first)
        XCTAssertEqual(source.head.catalog, .vk)
        XCTAssertEqual(source.tracks.map(\.ref), ["catalog:vk-file:-12_34", "catalog:vk-file:-12_34"])
        XCTAssertTrue(source.tracks.allSatisfy { $0.url == nil && !$0.available })
    }

    func testDeezerFileKeepsItsOwnIdentity() throws {
        let data = Data(#"{"provider":"deezer","title":"List","tracks":[{"id":"1234","title":"Song","artist":"Artist","preview":"https://example.invalid/preview"}]}"#.utf8)
        let source = try XCTUnwrap(ApplePlaylistFile.parse(data).first)
        XCTAssertEqual(source.head.catalog, .deezer)
        XCTAssertTrue(ApplePlaylistFile.isSource(source.head.source))
        XCTAssertEqual(source.tracks.first?.ref, "catalog:deezer-file:1234")
        XCTAssertNil(source.tracks.first?.url)
    }

    func fixture(playlists: [[String: Any]]? = nil, rows: [String: Any]? = nil) throws -> Data {
        let own: [[String: Any]] = [
            ["Name": "Library", "Master": true, "Playlist Items": [["Track ID": 1]]],
            ["Name": "First", "Playlist Items": [["Track ID": 2], ["Track ID": 1], ["Track ID": 2]]],
            ["Name": "Second", "Playlist Items": [["Track ID": 1]]]
        ]
        let reference: [String: Any] = [
            "1": ["Name": "One", "Artist": "Artist A", "Persistent ID": "0011223344556677",
                  "Total Time": 120000, "Location": "file:///private/secret.mp3", "Account": "never keep this"],
            "2": ["Name": "Two", "Artist": "Artist B", "Total Time": 240000,
                  "Location": "https://secret.invalid/password=one", "URL": "https://notplayable.invalid/foo"]
        ]
        return try PropertyListSerialization.data(fromPropertyList: ["Tracks": rows ?? reference, "Playlists": playlists ?? own],
                                                   format: .xml, options: 0)
    }

    func testReadsOnlyRequestedPlaylistMetadataInOccurrenceOrder() throws {
        let collections = try ApplePlaylistFile.parse(fixture())
        XCTAssertEqual(collections.map { $0.head.title }, ["First", "Second"])
        let first = try XCTUnwrap(collections.first)
        XCTAssertEqual(first.tracks.map(\.title), ["Two", "One", "Two"])
        XCTAssertEqual(first.tracks.map(\.ref), ["catalog:apple-file:2", "catalog:apple-file:0011223344556677", "catalog:apple-file:2"])
        XCTAssertEqual(first.tracks.map(\.durationMs), [240000, 120000, 240000])
        XCTAssertEqual(first.head.source, "local-import:apple-xml:6e6094974f31f66d426027592d537074b3d3720275945c2798a040ec0d152705")
        XCTAssertNotEqual(first.head.source, collections[1].head.source)
        XCTAssertTrue(first.tracks.allSatisfy { !ImportMatcher.keepsOwn($0.ref) && $0.url == nil && !$0.available })
        let json = String(decoding: try JSONEncoder().encode(first.tracks), as: UTF8.self)
        XCTAssertFalse(json.contains("secret"))
        XCTAssertFalse(json.contains("never keep"))
        XCTAssertFalse(json.contains("notplayable"))
    }

    func testOfficialHTTPSDeclarationAndContentIdentity() throws {
        let xml = String(decoding: try fixture(), as: UTF8.self)
            .replacingOccurrences(of: "http://www.apple.com/DTDs/PropertyList-1.0.dtd",
                                  with: "https://www.apple.com/DTDs/PropertyList-1.0.dtd")
        let current = try ApplePlaylistFile.parse(Data(xml.utf8))
        let original = try ApplePlaylistFile.parse(fixture())
        XCTAssertEqual(current, original)
        let legacy = xml.replacingOccurrences(of: "-//Apple//DTD PLIST 1.0//EN", with: "-//Apple Computer//DTD PLIST 1.0//EN")
        XCTAssertEqual(try ApplePlaylistFile.parse(Data(legacy.utf8)), original)
        let legacyHTTP = legacy.replacingOccurrences(of: "https://www.apple.com/DTDs/PropertyList-1.0.dtd",
                                                      with: "http://www.apple.com/DTDs/PropertyList-1.0.dtd")
        XCTAssertEqual(try ApplePlaylistFile.parse(Data(legacyHTTP.utf8)), original)
        let unknown = legacy.replacingOccurrences(of: "-//Apple Computer//DTD PLIST 1.0//EN", with: "-//Unknown//DTD PLIST 1.0//EN")
        XCTAssertThrowsError(try ApplePlaylistFile.parse(Data(unknown.utf8)))
        let dtd = #"<!DOCTYPE plist PUBLIC "-//Apple Computer//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">"#
        let duplicate = legacyHTTP.replacingOccurrences(of: dtd, with: dtd + "\n" + dtd)
        XCTAssertThrowsError(try ApplePlaylistFile.parse(Data(duplicate.utf8)))
        let embedded = legacyHTTP.replacingOccurrences(of: dtd, with: "").replacingOccurrences(of: #"<plist version="1.0">"#,
                                                                                               with: #"<plist version="1.0">"# + dtd)
        XCTAssertThrowsError(try ApplePlaylistFile.parse(Data(embedded.utf8)))
        XCTAssertNotEqual(current[0].head.source, ApplePlaylistFile.sourceRef(title: current[0].head.title,
                                                                           ordered: current[0].tracks.reversed().map(Optional.some) + [nil]))
    }

    func testRejectsOversizedMalformedAndUnsafeInput() throws {
        XCTAssertThrowsError(try ApplePlaylistFile.parse(Data(repeating: 0, count: ApplePlaylistFile.maxBytes + 1)))
        let partial = try ApplePlaylistFile.parse(fixture(playlists: [["Name": "Bad", "Playlist Items": [["Track ID": 1], ["Track ID": 99]]]]))
        XCTAssertEqual(partial[0].head.partial, true)
        XCTAssertEqual(partial[0].head.total, 2)
        XCTAssertEqual(partial[0].tracks.count, 1)
        XCTAssertThrowsError(try ApplePlaylistFile.parse(fixture(playlists: [["Name": "Bad", "Playlist Items": Array(repeating: ["Track ID": 1], count: 2001)]])))
        XCTAssertThrowsError(try ApplePlaylistFile.parse(fixture(playlists: [["Name": "Bad", "Playlist Items": [["Track ID": true]]]])))
        XCTAssertThrowsError(try ApplePlaylistFile.parse(Data("""
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE plist [<!ENTITY x SYSTEM "file:///private/secret">]>
        <plist version="1.0"><string>&x;</string></plist>
        """.utf8)))
        XCTAssertThrowsError(try ApplePlaylistFile.parse(Data(("<plist>" + String(repeating: "<array>", count: 100) + "<string>X</string>" + String(repeating: "</array>", count: 100) + "</plist>").utf8)))
    }

    @MainActor func testFilePreviewAndMatchesPreserveExplicitRepeatWithoutReadNetwork() async throws {
        let source = try XCTUnwrap(ApplePlaylistFile.parse(fixture()).first)
        let backend = PlaylistImportTests.Stub()
        backend.searchOrder = [.ym]
        backend.results[.ym] = [makeTrack("ym:1", "Artist A", title: "One", durationMs: 120000),
                               makeTrack("ym:2", "Artist B", title: "Two", durationMs: 240000)]
        var preview = ImportState.empty
        for await event in PlaylistImport.events(source, backend: backend) { preview.apply(event) }
        XCTAssertEqual(ImportReport(preview).includingRepeats.map(\.ref), ["ym:2", "ym:1", "ym:2"])
        XCTAssertEqual(ImportReport(preview).tracks.map(\.ref), ["ym:2", "ym:1"])
        XCTAssertEqual(PlaylistImport.summary(preview).matched, 3)
    }
}
