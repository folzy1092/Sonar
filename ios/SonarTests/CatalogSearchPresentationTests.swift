import XCTest
@testable import Sonar

final class CatalogSearchPresentationTests: XCTestCase {
    func testOneSharedKindSelectorOnlyOffersReachableOperations() {
        XCTAssertEqual(CatalogSearchPresentation.kinds(.apple), [.tracks, .albums, .artists])
        XCTAssertEqual(CatalogSearchPresentation.kinds(.deezer), [.tracks, .albums, .artists, .playlists])
        XCTAssertEqual(CatalogSearchPresentation.kinds(.vk), [])
        XCTAssertNil(CatalogSearchPresentation.category(.all, provider: .apple))
        XCTAssertNil(CatalogSearchPresentation.category(.playlists, provider: .apple))
        XCTAssertNil(CatalogSearchPresentation.category(.tracks, provider: .vk))
        XCTAssertEqual(CatalogSearchPresentation.category(.playlists, provider: .deezer), .playlist)
    }

    func testOnlyCanonicalMetadataImportActions() {
        XCTAssertEqual(CatalogSearchPresentation.importURL("42", kind: .track, provider: .apple, storefront: "us"), "https://music.apple.com/us/song/-/42")
        XCTAssertEqual(CatalogSearchPresentation.importURL("42", kind: .album, provider: .apple, storefront: "gb"), "https://music.apple.com/gb/album/-/42")
        XCTAssertEqual(CatalogSearchPresentation.importURL("42", kind: .playlist, provider: .deezer, storefront: "us"), "https://www.deezer.com/playlist/42")
        XCTAssertNil(CatalogSearchPresentation.importURL("42", kind: .artist, provider: .deezer, storefront: "us"))
        XCTAssertNil(CatalogSearchPresentation.importURL("42", kind: .playlist, provider: .apple, storefront: "us"))
        XCTAssertNil(CatalogSearchPresentation.importURL("42", kind: .track, provider: .vk, storefront: "us"))
        XCTAssertNil(CatalogSearchPresentation.importURL("42/other", kind: .track, provider: .apple, storefront: "us"))
        XCTAssertNil(CatalogSearchPresentation.importURL("42", kind: .track, provider: .apple, storefront: "../"))
        XCTAssertNil(CatalogSearchPresentation.importURL("9999999999999999999", kind: .track, provider: .deezer, storefront: "us"))
    }

    func testCatalogueCapabilityDoesNotPretendToPlayOrConnect() throws {
        let response = try JSONDecoder().decode(CatalogCapabilitySnapshot.self, from: Data(#"{"providers":{"apple":{"itunes":true,"search":false,"playlist_import":false},"deezer":{"search":false,"playlist_import":false},"vk":{"search":true}}}"#.utf8))
        XCTAssertTrue(response.permitsSearch(.apple))
        XCTAssertFalse(response.permitsSearch(.deezer))
        XCTAssertFalse(response.permitsSearch(.vk))
        XCTAssertEqual(response.summary(.apple), CatalogSearchPresentation.albumSearch)
        XCTAssertEqual(response.summary(.deezer), CatalogSearchPresentation.fileImport)
        XCTAssertEqual(response.summary(.vk), CatalogSearchPresentation.linksAndFile)
        XCTAssertTrue(response.permitsImport(.apple, kind: .track))
        XCTAssertFalse(response.permitsImport(.apple, kind: .playlist))
        XCTAssertFalse(response.permitsImport(.deezer, kind: .track))
        XCTAssertFalse(response.permitsImport(.vk, kind: .track))
        let allowed = try JSONDecoder().decode(CatalogCapabilitySnapshot.self, from: Data(#"{"providers":{"deezer":{"search":true}}}"#.utf8))
        XCTAssertTrue(allowed.permitsSearch(.deezer))
        XCTAssertFalse(allowed.permitsSearch(.apple))
        XCTAssertNil(allowed.searchAvailability(.apple))
        XCTAssertNil(allowed.summary(.deezer), "missing import capability is unknown, not connected")
        XCTAssertFalse(allowed.permitsImport(.deezer, kind: .album))
        let searchOnly = try JSONDecoder().decode(CatalogCapabilitySnapshot.self, from: Data(#"{"providers":{"deezer":{"search":true,"playlist_import":false}}}"#.utf8))
        XCTAssertTrue(searchOnly.permitsSearch(.deezer))
        XCTAssertFalse(searchOnly.permitsImport(.deezer, kind: .track))
        XCTAssertEqual(searchOnly.summary(.deezer), CatalogSearchPresentation.searchAndFile)
        let full = try JSONDecoder().decode(CatalogCapabilitySnapshot.self, from: Data(#"{"providers":{"apple":{"itunes":true,"playlist_import":true}}}"#.utf8))
        XCTAssertEqual(full.summary(.apple), CatalogSearchPresentation.fullCatalog)
        XCTAssertTrue(full.permitsImport(.apple, kind: .playlist))
        XCTAssertFalse(full.permitsImport(.apple, kind: .artist))
    }

    func testArtworkRejectsArbitraryMedia() {
        XCTAssertNil(CatalogSearchPresentation.artwork(nil))
        XCTAssertNil(CatalogSearchPresentation.artwork("https://example.test/cover.png"))
        XCTAssertNil(CatalogSearchPresentation.artwork("https://is1-ssl.mzstatic.com/preview.mp3"))
        XCTAssertNil(CatalogSearchPresentation.artwork("https://is1-ssl.mzstatic.com/cover.jpg?token=private"))
        XCTAssertEqual(CatalogSearchPresentation.artwork("https://is1-ssl.mzstatic.com/cover.jpg"), "https://is1-ssl.mzstatic.com/cover.jpg")
    }
}
