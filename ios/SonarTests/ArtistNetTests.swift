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
            let route = request.value(forHTTPHeaderField: "Authorization") == nil ? url : "account:" + url
            let body = Self.routes.first { route.contains($0.0) }?.1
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

    func testIncompletePublicTrackCanBeCheckedByConnectedAccountBeforeFallback() async {
        let incomplete = publicTrack().replacingOccurrences(of: "public-fixture", with: "")
        for body in [incomplete, publicTrack(streamable: false),
                     publicTrack().replacingOccurrences(of: "progressive", with: "unsupported")] {
            let sc = SoundCloud(clientId: "guest", oauthToken: nil, session: session([("/tracks/7", body)]))
            do { _ = try await sc.publicPlayback("7"); XCTFail("Неполной карточки недостаточно для потока") }
            catch {
                XCTAssertTrue(SoundCloudRepair.mayTryPersonalPlayback(after: error))
                XCTAssertFalse(FallbackGate.mayRetryOwn(error))
            }
            XCTAssertEqual(Stub.seen.count, 1)
            XCTAssertNil(Stub.headers.first ?? nil)
        }
    }

    #if DEBUG
    func testWidgetPrecedesReserveOnlyAfterNativeSourcesFail() async throws {
        let track = Track(ref: "sc:7", title: "Fixture", artist: "Artist", artists: [],
                          durationMs: 120000, explicit: false, available: true)
        let encrypted = publicTrack(policy: "MONETIZE")
            .replacingOccurrences(of: "progressive", with: "cbc-encrypted-hls")
            .replacingOccurrences(of: #""sharing":"public""#, with: #""sharing":"public","embeddable_by":"all""#)
        let noGrant = encrypted.replacingOccurrences(of: #""track_authorization":"public-fixture","#, with: "")
        for (connected, card) in [(false, encrypted), (true, encrypted), (false, noGrant)] {
            let s = session([("/tracks/7", card)])
            let core = MusicCore(testSoundCloud: .init(clientId: "test", oauthToken: connected ? "fixture" : nil), session: s)
            do { _ = try await core.playable(track, allowWidget: true); XCTFail("Ожидался виджет") }
            catch let request as SoundCloudWidgetRequest { XCTAssertEqual(request.id, "7") }
            XCTAssertEqual(Stub.headers.map { $0 != nil }, connected ? [false, true] : [false])
        }

        let s = session([("account:https://api-v2.soundcloud.com/tracks/7", publicTrack()),
                         ("/tracks/7", encrypted), ("/media/fixture", #"{"url":"https://fixture.invalid/ok"}"#)])
        let core = MusicCore(testSoundCloud: .init(clientId: "test", oauthToken: "fixture"), session: s)
        let original = try await core.playable(track, allowWidget: true)
        XCTAssertNil(original.via)
        XCTAssertEqual(Stub.headers.map { $0 != nil }, [false, true, true])
    }

    func testPlayableChecksTheConnectedAccountBeforeLeavingSoundCloud() async throws {
        let track = Track(ref: "sc:7", title: "Fixture", artist: "Artist", artists: [],
                          durationMs: 120000, explicit: false, available: true)
        let guest = publicTrack().replacingOccurrences(of: "public-fixture", with: "")
        let personal = publicTrack().replacingOccurrences(of: "public-fixture", with: "account-fixture")
            .replacingOccurrences(of: "/media/fixture", with: "/media/own")
        let s = session([("account:https://api-v2.soundcloud.com/tracks/7", personal), ("/tracks/7", guest),
                         ("/media/own", #"{"url":"https://fixture.invalid/own"}"#)])
        let core = MusicCore(testSoundCloud: .init(clientId: "test", oauthToken: "synthetic"), session: s)
        let trace = PlaybackTraceTests.Capture()
        let played = try await HTTP.$playbackObserver.withValue({ trace.add($0) }) {
            try await core.playable(track)
        }
        XCTAssertEqual(trace.events.filter { $0.hasPrefix("sc.track.") },
                       ["sc.track.grant sc tracks 0 0", "sc.track.account sc tracks 0 0"])
        XCTAssertNil(played.via)
        XCTAssertFalse(played.preview)
        XCTAssertEqual(Stub.seen.count, 3)
        XCTAssertTrue(Stub.seen.last?.contains("track_authorization=account-fixture") == true)
        XCTAssertEqual(Stub.headers.map { $0 != nil }, [false, true, true])
    }

    func testMonetizedHLSStaysOnSoundCloudWithoutFallback() async throws {
        let track = Track(ref: "sc:7", title: "Fixture", artist: "Artist", artists: [],
                          durationMs: 120000, explicit: false, available: true)
        let guest = publicTrack(policy: "MONETIZE").replacingOccurrences(of: "progressive", with: "hls")
            .replacingOccurrences(of: "audio/mpeg", with: "audio/mp4")
        let s = session([("/tracks/7", guest), ("/media/fixture", #"{"url":"https://fixture.invalid/ok.m3u8"}"#)])
        let core = MusicCore(testSoundCloud: .init(clientId: "test", oauthToken: "synthetic"), session: s)
        let played = try await core.playable(track)
        XCTAssertNil(played.via)
        XCTAssertFalse(played.preview)
        XCTAssertEqual(Stub.headers.map { $0 != nil }, [false, false])
        XCTAssertTrue(Stub.seen.last?.contains("/media/fixture") == true)
    }

    func testPlayableSkipsAccountIfStaleMissingOrTrackBlocked() async {
        let track = Track(ref: "sc:7", title: "Fixture", artist: "Artist", artists: [],
                          durationMs: 120000, explicit: false, available: true)
        let partial = publicTrack(streamable: false)
        for (card, token, stale) in [(partial, nil as String?, false), (partial, "synthetic", true),
                                     (publicTrack(policy: "BLOCK"), "synthetic", false),
                                     (publicTrack(id: 8), "synthetic", false)] {
            let s = session([("/tracks/7", card)])
            let core = MusicCore(testSoundCloud: .init(clientId: "test", oauthToken: token), session: s, stale: stale)
            do { _ = try await core.playable(track); XCTFail("Поток не разрешён") } catch {}
            XCTAssertEqual(Stub.headers.map { $0 != nil }, [false])
        }
    }
    #endif

    func testMonetizedTrackStillRequiresAccessAndSupportedFormat() async throws {
        let card = publicTrack(policy: "MONETIZE")
        for body in [publicTrack(policy: "MONETIZE", streamable: false),
                     card.replacingOccurrences(of: "public-fixture", with: ""),
                     card.replacingOccurrences(of: #""streamable":true,"#, with: ""),
                     card.replacingOccurrences(of: "progressive", with: "cbc-encrypted-hls"),
                     card.replacingOccurrences(of: "progressive", with: "ctr-encrypted-hls"),
                     card.replacingOccurrences(of: #""title":"fixture""#, with: #""access":"blocked""#),
                     card.replacingOccurrences(of: #""title":"fixture""#, with: #""access":"preview""#)] {
            for personal in [false, true] {
                let sc = SoundCloud(clientId: "test", oauthToken: personal ? "synthetic" : nil,
                                    session: session([("/tracks/7", body)]))
                do {
                    _ = try await (personal ? sc.accountPlayback("7") : sc.publicPlayback("7"))
                    XCTFail("Ожидался отказ до запроса звука")
                } catch {}
                XCTAssertEqual(Stub.seen.count, 1)
            }
        }
        let preview = publicTrack(policy: "MONETIZE", snipped: true)
        let s = session([("/tracks/7", preview), ("/media/fixture", #"{"url":"https://fixture.invalid/short"}"#)])
        let result = try await SoundCloud(clientId: "test", oauthToken: "synthetic", session: s).accountPlayback("7")
        XCTAssertTrue(result.preview)
        XCTAssertThrowsError(try result.fullSource())
    }

    func testAccountNeverTurnsWrongOrRestrictedCardIntoFullStream() async throws {
        for body in [publicTrack(id: 8), publicTrack(policy: "BLOCK"), publicTrack(policy: "UNKNOWN"),
                     publicTrack(streamable: false), publicTrack(policy: "SNIP"),
                     publicTrack().replacingOccurrences(of: "api-v2.soundcloud.com", with: "fixture.invalid"),
                     publicTrack().replacingOccurrences(of: "public-fixture", with: "")] {
            let sc = SoundCloud(clientId: "test", oauthToken: "synthetic", session: session([("/tracks/7", body)]))
            do { _ = try await sc.accountPlayback("7"); XCTFail("Некорректная карточка") } catch {}
            XCTAssertEqual(Stub.seen.count, 1)
        }
        let s = session([("/tracks/7", publicTrack(policy: "SNIP", snipped: true)),
                         ("/media/fixture", #"{"url":"https://fixture.invalid/short"}"#)])
        let played = try await SoundCloud(clientId: "test", oauthToken: "synthetic", session: s).accountPlayback("7")
        XCTAssertThrowsError(try played.fullSource()) { XCTAssertEqual(($0 as? Unplayable)?.reason, .preview) }
    }

    func testBrokenTopVariantDoesNotHideUsableSoundCloudStream() async throws {
        let broken = #"{"url":"https://fixture.invalid/broken","format":{"protocol":"hls","mime_type":"audio/mp4"}}"#
        for short in [false, true] {
            let body = publicTrack(snipped: short).replacingOccurrences(of: #""transcodings":["#, with: #""transcodings":["# + broken + ",")
            let s = session([("/tracks/7", body), ("/media/fixture", #"{"url":"https://fixture.invalid/ok"}"#)])
            let played = try await SoundCloud(clientId: "guest", oauthToken: nil, session: s).publicPlayback("7")
            XCTAssertEqual(played.preview, short)
            XCTAssertEqual(Stub.seen.count, 2)
            XCTAssertTrue(Stub.seen.last?.contains("/media/fixture") == true)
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
