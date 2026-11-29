import XCTest
@testable import Sonar
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Страница исполнителя по сети (IOS_COMPACT Э6, хвост ревью): разбор «Похожих» SoundCloud и Яндекса и все треки
/// SoundCloud страницами по `next_href` — на подставных ответах, без сети.
final class ArtistNetTests: XCTestCase {
    /// Подставной ответ: первый маршрут, чья подстрока есть в адресе; нет — 404.
    final class Stub: URLProtocol {
        nonisolated(unsafe) static var routes: [(String, String)] = []
        nonisolated(unsafe) static var seen: [String] = []

        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

        override func startLoading() {
            let url = request.url?.absoluteString ?? ""
            Self.seen.append(url)
            let body = Self.routes.first { url.contains($0.0) }?.1
            let response = HTTPURLResponse(url: request.url!, statusCode: body == nil ? 404 : 200, httpVersion: nil,
                                           headerFields: ["Content-Type": "application/json"])!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: Data((body ?? "{}").utf8))
            client?.urlProtocolDidFinishLoading(self)
        }

        override func stopLoading() {}
    }

    private func session(_ routes: [(String, String)]) -> URLSession {
        Stub.routes = routes
        Stub.seen = []
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [Stub.self]
        return URLSession(configuration: config)
    }

    private static func scTrack(_ id: Int) -> String {
        #"{"id":\#(id),"title":"t\#(id)","duration":1000,"user":{"id":1,"username":"kyle"},"media":{"transcodings":[]}}"#
    }

    func testSoundCloudAllTracksFollowNextHrefUpToMax() async throws {
        let s = session([
            ("offset=2", #"{"collection":[\#(Self.scTrack(3)),\#(Self.scTrack(4))]}"#),
            ("/users/1/tracks", #"{"collection":[\#(Self.scTrack(1)),\#(Self.scTrack(2))],"next_href":"https://api-v2.soundcloud.com/users/1/tracks?offset=2"}"#),
        ])
        let sc = SoundCloud(clientId: "cid", oauthToken: nil, session: s)
        let all = try await sc.allUserTracks("1", max: 3)
        XCTAssertEqual(all.map { $0["id"].int }, [1, 2, 3], "вторая страница по next_href, обрезка по max")
        XCTAssertEqual(Stub.seen.count, 2)
        let one = try await sc.allUserTracks("1", max: 2)
        XCTAssertEqual(one.count, 2)
        XCTAssertEqual(Stub.seen.count, 3, "набрали max на первой странице — дальше не ходим")
    }

    func testSoundCloudRelatedArtists() async throws {
        let s = session([("/users/1/relatedartists", #"{"collection":[{"id":7,"username":"bones","followers_count":5,"avatar_url":"https://i1.sndcdn.com/avatars-x-large.jpg"},{"username":"без id"}]}"#)])
        let artists = try await SoundCloud(clientId: "cid", oauthToken: nil, session: s).relatedArtists("1")
        XCTAssertEqual(artists.map(\.ref), ["sca:7"], "битая запись — мимо")
        XCTAssertEqual(artists.first?.name, "bones")
        XCTAssertEqual(artists.first?.followers, 5)
    }

    func testYandexSimilarArtists() async throws {
        let s = session([("/artists/41191/similar", #"{"result":{"artist":{"id":41191,"name":"Земфира"},"similarArtists":[{"id":"9","name":"Сплин","likesCount":3},{"name":"без id"}]}}"#)])
        let artists = try await Yandex(token: "y0_x", session: s).similarArtists("41191")
        XCTAssertEqual(artists.map(\.ref), ["yma:9"])
        XCTAssertEqual(artists.first?.name, "Сплин")
    }
}
