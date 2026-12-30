import XCTest
import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
@testable import Sonar

/// Every request is intercepted. No actual provider, account, CDN or audio is used.
private final class YandexPreviewProtocol: URLProtocol, @unchecked Sendable {
    private static let lock = NSLock()
    private nonisolated(unsafe) static var paths: [String: [String]] = [:]

    static func register(full: Bool) -> String {
        let id = (full ? "full-" : "preview-") + UUID().uuidString
        lock.withLock { paths[id] = [] }
        return id
    }

    static func requests(_ id: String) -> [String] {
        lock.withLock { paths[id] ?? [] }
    }

    static func forget(_ id: String) {
        _ = lock.withLock { paths.removeValue(forKey: id) }
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    override func startLoading() {
        guard let url = request.url else { return fail() }
        let path = url.path
        let components = path.split(separator: "/")
        let id: String
        if path == "/get-file-info" {
            guard let track = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first(where: { $0.name == "trackId" })?.value else { return fail() }
            id = track
        } else if components.count == 3, components[0] == "tracks", components[2] == "download-info" {
            id = String(components[1])
        } else if components.count == 3, components[0] == "fixture" {
            id = String(components[2])
        } else { return fail() }
        let known = Self.lock.withLock { () -> Bool in
            guard Self.paths[id] != nil else { return false }
            Self.paths[id]?.append(path)
            return true
        }
        guard known else { return fail() }
        let body: String
        if path == "/get-file-info" {
            body = #"{"result":{"downloadInfo":{"codec":"flac-mp4","transport":"raw","preview":true,"url":"https://cdn.invalid/preview.mp4"}}}"#
        } else if path.hasSuffix("/download-info") {
            let preview = #"{"codec":"mp3","bitrateInKbps":320,"preview":true,"downloadInfoUrl":"https://fixture.invalid/fixture/preview/\#(id)"}"#
            let full = #"{"codec":"mp3","bitrateInKbps":192,"downloadInfoUrl":"https://fixture.invalid/fixture/full/\#(id)"}"#
            body = "{\"result\":[" + preview + (id.hasPrefix("full-") ? "," + full : "") + "]}"
        } else if path == "/fixture/full/\(id)" {
            body = "<download-info><host>cdn.invalid</host><path>/synthetic</path><ts>1</ts><s>fixture</s></download-info>"
        } else { return fail() }
        guard let response = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil) else { return fail() }
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data(body.utf8))
        client?.urlProtocolDidFinishLoading(self)
    }

    private func fail() {
        client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
    }
}

@MainActor
final class YandexPreviewTests: XCTestCase {
    private func provider() -> (URLSession, Yandex) {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [YandexPreviewProtocol.self]
        let session = URLSession(configuration: configuration)
        return (session, Yandex(token: "fixture", session: session))
    }

    func testPreviewOnlyRejectsBeforeMediaResolution() async throws {
        let id = YandexPreviewProtocol.register(full: false)
        let (session, yandex) = provider()
        defer { session.invalidateAndCancel(); YandexPreviewProtocol.forget(id) }
        do {
            _ = try await yandex.stream(id, allowLossless: false)
            XCTFail("provider-marked preview must not produce a stream")
        } catch let error as Unplayable {
            XCTAssertEqual(error.reason, .preview)
            XCTAssertNil(Unplayable.preview(of: error))
        }
        XCTAssertEqual(YandexPreviewProtocol.requests(id), ["/tracks/\(id)/download-info"])
    }

    func testFlaggedLosslessAndMp3PreviewCannotWinOverFullMp3() async throws {
        let id = YandexPreviewProtocol.register(full: true)
        let (session, yandex) = provider()
        defer { session.invalidateAndCancel(); YandexPreviewProtocol.forget(id) }
        let source = try await yandex.stream(id, allowLossless: true)
        let xml = "<download-info><host>cdn.invalid</host><path>/synthetic</path><ts>1</ts><s>fixture</s></download-info>"
        let url = try XCTUnwrap(Yandex.signedLink(xml).flatMap(URL.init(string:)))
        XCTAssertEqual(source, .file(url: url, quality: "MP3 192"))
        XCTAssertEqual(YandexPreviewProtocol.requests(id), ["/get-file-info", "/tracks/\(id)/download-info", "/fixture/full/\(id)"])
    }
}
