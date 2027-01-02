import Foundation
import XCTest
@testable import Sonar

/// Проверяем контракты каталога локально. Любой другой маршрут, включая поиск треков, провалит тест.
private final class GenreCatalogFixture: URLProtocol, @unchecked Sendable {
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    override func startLoading() {
        guard let url = request.url else { return }
        let args = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
        func value(_ key: String) -> String? { args.first { $0.name == key }?.value }
        let body: String
        switch url.path {
        case "/charts":
            XCTAssertEqual(value("genre"), "soundcloud:genres:rock")
            XCTAssertEqual(value("kind"), "top")
            XCTAssertNil(value("q"))
            body = #"{"collection":[{"track":{"id":11,"title":"Cloud","genre":"Indie Rock"}},{"track":{"id":12,"title":"Rock","genre":"Pop","tag_list":"rock"}}]}"#
        case "/search/playlists_without_albums":
            XCTAssertEqual(value("q"), "rock")
            body = #"{"collection":[{"tracks":[{"id":11,"title":"Cloud","genre":"Rock"},{"id":13},{"id":14,"title":"Rock Anthem","genre":"Jazz"},{"id":15,"title":"Song","genre":"rock","policy":"BLOCK"}]}]}"#
        case "/tracks":
            XCTAssertEqual(value("ids"), "13")
            body = #"[{"id":13,"title":"Sunrise","tag_list":"\"Hard Rock\" live"}]"#
        case "/search":
            XCTAssertEqual(value("type"), "playlist")
            XCTAssertEqual(value("text"), "Электроника")
            body = #"{"result":{"playlists":{"results":[{"owner":{"uid":123},"kind":4}]}}}"#
        case "/users/123/playlists/4":
            body = #"{"result":{"tracks":[{"track":{"id":10,"title":"Echo","albums":[{"genre":"techno"}]}},{"track":{"id":11,"title":"Электроника","albums":[{"genre":"rock"}]}},{"track":{"id":10,"title":"Echo","albums":[{"genre":"techno"}]}},{"track":{"id":12,"title":"Air","available":false,"albums":[{"genre":"electronics"}]}}]}}"#
        default:
            XCTFail("Неожиданный путь \(url.path)")
            client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
            return
        }
        let response = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data(body.utf8))
        client?.urlProtocolDidFinishLoading(self)
    }
}

@MainActor
final class SearchGenreTests: XCTestCase {
    private func session() -> URLSession {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [GenreCatalogFixture.self]
        return URLSession(configuration: config)
    }

    func testAllTilesUseDistinctGenreKeys() {
        let examples: [SearchGenre: [String]] = [
            .pop: ["Pop", "K-Pop", "Поп-музыка"], .rock: ["Hard Rock", "Русский рок", "rusrock"],
            .electronic: ["Dance & EDM", "House", "Drum & Bass", "Electronics"],
            .hiphop: ["Hip-hop & Rap", "русский рэп", "HIP HOP", "rap", "trap"],
            .jazz: ["Jazz & Blues", "Джаз"], .classical: ["Классика", "Classical", "Neoclassical"]
        ]
        XCTAssertEqual(Set(SearchGenre.allCases.map(\.chartKey)).count, 6)
        for genre in SearchGenre.allCases {
            XCTAssertTrue(genre.matches(primary: genre.rawValue))
            for example in examples[genre] ?? [] {
                XCTAssertEqual(SearchGenre.allCases.filter { $0.matches(primary: example) }, [genre], example)
            }
        }
    }

    func testRejectsUnrelatedAndMisleadingTags() {
        XCTAssertFalse(SearchGenre.rock.matches(primary: "Pop", tags: "rock"))
        XCTAssertFalse(SearchGenre.rock.matches(primary: nil, tags: "rocket #bedrock"))
        XCTAssertFalse(SearchGenre.hiphop.matches(primary: nil, tags: "grape trapdoor"))
        XCTAssertFalse(SearchGenre.pop.matches(primary: "popular"))
        XCTAssertFalse(SearchGenre.classical.matches(primary: "Classic Rock"))
        XCTAssertFalse(SearchGenre.jazz.matches(primary: nil))
        XCTAssertTrue(SearchGenre.hiphop.matches(primary: "Music", tags: #"live "Hip Hop" new"#))
    }

    func testChartAndPlaylistTracksAreCheckedIndividually() async throws {
        let http = session()
        defer { http.invalidateAndCancel() }
        let client = SoundCloud(clientId: "fixture", session: http)
        let rows = try await client.genreTracks(.rock)
        XCTAssertEqual(rows.compactMap(SoundCloud.parseTrack).map(\.ref), ["sc:11", "sc:13"])
    }

    func testYandexUsesAlbumGenres() async throws {
        let http = session()
        defer { http.invalidateAndCancel() }
        let client = Yandex(token: "fixture", session: http)
        let rows = try await client.genreTracks(.electronic)
        XCTAssertEqual(rows.map(\.ref), ["ym:10"])
    }
}
