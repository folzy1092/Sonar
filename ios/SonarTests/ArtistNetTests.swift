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
        nonisolated(unsafe) static var headers: [String?] = []
        nonisolated(unsafe) static var handlesCookies: [Bool] = []

        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

        override func startLoading() {
            let url = request.url?.absoluteString ?? ""
            Self.seen.append(url)
            Self.headers.append(request.value(forHTTPHeaderField: "Authorization"))
            Self.handlesCookies.append(request.httpShouldHandleCookies)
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
        Stub.headers = []
        Stub.handlesCookies = []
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

    private func publicTrack(id: Int = 7, sharing: String = "public", policy: String = "ALLOW",
                             streamable: Bool = true, snipped: Bool = false) -> String {
        #"{"id":\#(id),"title":"fixture","sharing":"\#(sharing)","policy":"\#(policy)","streamable":\#(streamable),"track_authorization":"public-fixture","media":{"transcodings":[{"url":"https://api-v2.soundcloud.com/media/fixture","format":{"protocol":"progressive","mime_type":"audio/mpeg"},"snipped":\#(snipped)}]}}"#
    }

    func testPublicPlaybackUsesFreshPublicMetadataAndNoAccountHeaders() async throws {
        let s = session([("/tracks/7", publicTrack()), ("/media/fixture", #"{"url":"https://fixture.invalid/audio"}"#)])
        let sc = SoundCloud(clientId: "public-fixture", oauthToken: nil, session: s)
        let played = try await sc.publicPlayback("7")
        XCTAssertEqual(played.json["id"].int, 7)
        XCTAssertEqual(Stub.seen.count, 2)
        XCTAssertTrue(Stub.seen[1].contains("track_authorization=public-fixture"))
        XCTAssertTrue(Stub.headers.allSatisfy { $0 == nil })
        XCTAssertTrue(Stub.handlesCookies.allSatisfy { !$0 })
    }

    func testPublicPlaybackDoesNotResolveWrongPrivateBlockedOrUnknownTrack() async {
        for fixture in [publicTrack(id: 8), publicTrack(sharing: "private"), publicTrack(policy: "BLOCK"),
                        publicTrack(policy: "UNKNOWN"), publicTrack(streamable: false), publicTrack(policy: "SNIP")] {
            let sc = SoundCloud(clientId: "public-fixture", oauthToken: nil, session: session([("/tracks/7", fixture)]))
            do { _ = try await sc.publicPlayback("7"); XCTFail("not a public full grant") }
            catch {
                XCTAssertEqual(Stub.seen.count, 1, "must never request a stream URL")
                if fixture.contains(#""policy":"BLOCK""#) || fixture.contains(#""id":8"#) || fixture.contains(#""policy":"UNKNOWN""#) {
                    XCTAssertFalse(SoundCloudRepair.mayTryPersonalPlayback(after: error))
                }
            }
        }
    }

    func testPublicPlaybackDoesNotUsePersonalCredentialsAndPreservesSnippet() async throws {
        let routes = [("/tracks/7", publicTrack(policy: "SNIP", snipped: true)), ("/media/fixture", #"{"url":"https://fixture.invalid/preview"}"#)]
        let s = session(routes)
        let privateClient = SoundCloud(clientId: "fixture", oauthToken: "synthetic-personal", session: s)
        do { _ = try await privateClient.publicPlayback("7"); XCTFail("personal client used") }
        catch { XCTAssertTrue(Stub.seen.isEmpty) }
        let played = try await SoundCloud(clientId: "fixture", oauthToken: nil, session: s).publicPlayback("7")
        XCTAssertTrue(SoundCloud.isSnippet(played.json))
        XCTAssertEqual(Stub.seen.count, 2)
        XCTAssertTrue(Stub.headers.allSatisfy { $0 == nil })
    }

    func testYandexSimilarArtists() async throws {
        let s = session([("/artists/41191/similar", #"{"result":{"artist":{"id":41191,"name":"Земфира"},"similarArtists":[{"id":"9","name":"Сплин","likesCount":3},{"name":"без id"}]}}"#)])
        let artists = try await Yandex(token: "y0_x", session: s).similarArtists("41191")
        XCTAssertEqual(artists.map(\.ref), ["yma:9"])
        XCTAssertEqual(artists.first?.name, "Сплин")
    }
}
