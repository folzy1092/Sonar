import UIKit
import XCTest
@testable import Sonar

/// Обложки под размер и кэш `ImageLoader` (FIXES Э5б §5.1). Правила размеров — те же, что ПК `cover-size.test.ts`.
final class ImageLoaderTests: XCTestCase {
    func testSizedCoverMatchesPC() {
        let big = "https://i1.sndcdn.com/artworks-000-t500x500.jpg"
        XCTAssertEqual(CoverSize.sized(big, px: 46), "https://i1.sndcdn.com/artworks-000-large.jpg")
        XCTAssertEqual(CoverSize.sized(big, px: 176), "https://i1.sndcdn.com/artworks-000-t200x200.jpg")
        XCTAssertEqual(CoverSize.sized(big, px: 352), big)
        XCTAssertEqual(CoverSize.sized("https://i1.sndcdn.com/a-t500x500.png?x=1", px: 40), "https://i1.sndcdn.com/a-large.png?x=1")
        let ym = "https://avatars.yandex.net/get-music-content/1/a/400x400"
        XCTAssertEqual(CoverSize.sized(ym, px: 88), "https://avatars.yandex.net/get-music-content/1/a/100x100")
        XCTAssertEqual(CoverSize.sized(ym, px: 640), ym)
        XCTAssertEqual(CoverSize.sized("https://lh3.googleusercontent.com/abc=w544-h544-l90-rj", px: 92),
                       "https://lh3.googleusercontent.com/abc=w120-h120-l90-rj")
        XCTAssertEqual(CoverSize.sized("https://lh3.googleusercontent.com/abc=w60-h60-l90-rj", px: 92),
                       "https://lh3.googleusercontent.com/abc=w60-h60-l90-rj")
        XCTAssertEqual(CoverSize.sized("https://i.scdn.co/image/ab67616d0000b273deadbeef", px: 46),
                       "https://i.scdn.co/image/ab67616d00004851deadbeef")
        XCTAssertEqual(CoverSize.sized("https://i.scdn.co/image/ab6761610000e5ebdeadbeef", px: 100),
                       "https://i.scdn.co/image/ab6761610000f178deadbeef")
        XCTAssertEqual(CoverSize.sized(big, px: 0), big)
        XCTAssertEqual(CoverSize.neededPx(44, scale: 3), 88, "плотность выше 2 не берём")
        XCTAssertEqual(CoverSize.neededPx(46, scale: 1.5), 69)
    }

    func testKeyAndRequestUseSizedURL() {
        let url = URL(string: "https://i1.sndcdn.com/a-t500x500.jpg")!
        XCTAssertEqual(ImageLoader.request(url, px: 88).absoluteString, "https://i1.sndcdn.com/a-large.jpg")
        XCTAssertNotEqual(ImageLoader.key(url, px: 88), ImageLoader.key(url, px: 600), "разный размер — разная запись")
        let file = URL(fileURLWithPath: "/tmp/cover-t500x500.jpg")
        XCTAssertEqual(ImageLoader.request(file, px: 88), file, "локальный файл — как есть")
    }

    func testSecondRequestComesFromMemory() async {
        CountingProtocol.reset()
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [CountingProtocol.self]
        let loader = ImageLoader(session: URLSession(configuration: config))
        let url = URL(string: "https://example.com/cover.png")!
        let first = await loader.image(url, px: 88)
        XCTAssertNotNil(first)
        XCTAssertNotNil(loader.cached(url, px: 88))
        let second = await loader.image(url, px: 88)
        XCTAssertNotNil(second)
        XCTAssertEqual(CountingProtocol.count, 1, "вторая выдача — из памяти, без сети")
    }

    func testVerifiedPortraitCanRecoverSameURLWithoutUnboundedRetries() async {
        let old = OfflineFlag.isOn
        OfflineFlag.set(false)
        defer { OfflineFlag.set(old) }
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [CountingProtocol.self]
        let loader = ImageLoader(session: URLSession(configuration: config))
        for recovered in [true, false] {
            CountingProtocol.reset()
            let path = recovered ? "transient" : "missing"
            let url = URL(string: "https://tile.invalid/\(path)")!
            let initial = await loader.image(url, px: 72)
            XCTAssertNil(initial)
            for _ in 0..<4 {
                let result = await loader.retryFriendPortrait(url, px: 72)
                XCTAssertEqual(result != nil, recovered)
            }
            XCTAssertEqual(CountingProtocol.count, 2)
        }
    }

    @MainActor
    func testProfileAvatarUsesOfflineCacheAndRetriesAfterMissingPhoto() async throws {
        let previous = OfflineFlag.isOn
        defer { OfflineFlag.set(previous) }
        OfflineFlag.set(true)
        CountingProtocol.reset()
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [CountingProtocol.self]
        let cache = URLCache(memoryCapacity: 1024 * 1024, diskCapacity: 0, diskPath: nil)
        let loader = ImageLoader(session: URLSession(configuration: config), cache: cache)
        let url = try XCTUnwrap(URL(string: "https://example.invalid/api/public/users/anna/avatar"))
        let miss = await loader.profileAvatar(url, px: 76)
        XCTAssertNil(miss)
        let response = try XCTUnwrap(HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil))
        let data = UIGraphicsImageRenderer(size: CGSize(width: 8, height: 8)).pngData { _ in }
        cache.storeCachedResponse(CachedURLResponse(response: response, data: data), for: URLRequest(url: url))
        let cached = await loader.profileAvatar(url, px: 76)
        XCTAssertNotNil(cached)
        XCTAssertEqual(CountingProtocol.count, 0)
        OfflineFlag.set(false)
        let online = await loader.profileAvatar(url, px: 76)
        XCTAssertNotNil(online)
        XCTAssertEqual(CountingProtocol.count, 1)
    }

    @MainActor
    func testOfflineMissDoesNotBlockCacheOrRetryAfterReconnection() async throws {
        let previous = OfflineFlag.isOn
        defer { OfflineFlag.set(previous) }
        CountingProtocol.reset()
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [CountingProtocol.self]
        let cache = URLCache(memoryCapacity: 1024 * 1024, diskCapacity: 0, diskPath: nil)
        let loader = ImageLoader(session: URLSession(configuration: config), cache: cache)
        let cachedURL = try XCTUnwrap(URL(string: "https://example.invalid/late.png"))
        let onlineURL = try XCTUnwrap(URL(string: "https://example.invalid/retry.png"))
        OfflineFlag.set(true)
        for source in [cachedURL, onlineURL] {
            let miss = await loader.image(source, px: 48)
            XCTAssertNil(miss)
        }
        let response = try XCTUnwrap(HTTPURLResponse(url: cachedURL, statusCode: 200, httpVersion: nil, headerFields: nil))
        let bytes = UIGraphicsImageRenderer(size: CGSize(width: 8, height: 8)).pngData { context in
            UIColor.blue.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 8, height: 8))
        }
        cache.storeCachedResponse(CachedURLResponse(response: response, data: bytes), for: URLRequest(url: cachedURL))
        let hit = await loader.image(cachedURL, px: 48)
        XCTAssertNotNil(hit)
        XCTAssertEqual(CountingProtocol.count, 0)
        OfflineFlag.set(false)
        let online = await loader.image(onlineURL, px: 48)
        XCTAssertNotNil(online)
        XCTAssertEqual(CountingProtocol.count, 1)
    }
}

/// Отдаёт картинку 300×300 и считает запросы.
private final class CountingProtocol: URLProtocol, @unchecked Sendable {
    nonisolated(unsafe) static var count = 0
    static func reset() { count = 0 }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        Self.count += 1
        if let url = request.url, url.path == "/missing" || (url.path == "/transient" && Self.count == 1) {
            client?.urlProtocol(self, didReceive: HTTPURLResponse(url: url, statusCode: 404, httpVersion: nil, headerFields: nil)!,
                                cacheStoragePolicy: .notAllowed)
            client?.urlProtocolDidFinishLoading(self)
            return
        }
        let png = UIGraphicsImageRenderer(size: CGSize(width: 300, height: 300)).pngData { ctx in
            UIColor.red.setFill()
            ctx.fill(CGRect(x: 0, y: 0, width: 300, height: 300))
        }
        let response = HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: png)
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}
