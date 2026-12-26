import XCTest
@testable import Sonar

/// O05. Только временные каталоги. ENOSPC воспроизводим на границах файловых операций.
@MainActor
final class DownloadCommitTests: XCTestCase {
    private let old = Data("ID3 previous".utf8)
    private let new = Data("ID3 next".utf8)
    // Эти ref совпадали после замены разделителей на «_».
    private let first = makeTrack("ym:a/1", "A")
    private let second = makeTrack("ym:a:1", "B")

    private func wait(_ condition: () async -> Bool) async throws {
        for _ in 0..<200 {
            if await condition() { return }
            try await Task.sleep(for: .milliseconds(10))
        }
        throw URLError(.timedOut)
    }

    private func seed(_ dir: URL) async throws -> URL {
        let store = DownloadStore(fetcher: FakeFetcher(body: old), directory: dir)
        store.download(first)
        try await wait { store.isDownloaded(first.ref) }
        return try XCTUnwrap(store.localURL(first.ref))
    }

    func testMoveAndIndexFailuresPreserveFilesAndIndexUntilRetry() async throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let original = try await seed(dir)
        let index = dir.appendingPathComponent("downloads.json")
        let originalIndex = try Data(contentsOf: index)
        let fetcher = FakeFetcher(body: new)
        let failurePoints: [DownloadStore.CommitIO] = [
            .init(move: { _, _ in throw POSIXError(.ENOSPC) }),
            // Настоящий сбой переноса. Родитель назначения — обычный файл.
            .init(move: { part, _ in
                try FileManager.default.moveItem(at: part, to: original.appendingPathComponent("blocked"))
            }),
            // После переноса осталась только часть байтов.
            .init(move: { part, to in
                try FileManager.default.moveItem(at: part, to: to)
                try Data("ID3".utf8).write(to: to)
            }),
            .init(writeIndex: { _, _ in throw POSIXError(.ENOSPC) }),
        ]
        for io in failurePoints {
            let store = DownloadStore(fetcher: fetcher, directory: dir, commitIO: io)
            let auth = try XCTUnwrap(store.singleOutputAuthorization(ref: first.ref))
            store.onSaved = { _ in XCTFail("успешного сохранения не было") }
            store.download(second)
            try await wait { !store.isQueued(second.ref) }
            XCTAssertTrue(store.isFailed(second.ref))
            XCTAssertFalse(store.isDownloaded(second.ref))
            XCTAssertNil(store.localURL(second.ref))
            XCTAssertTrue(store.retainsRenderAuthorization(auth))
            XCTAssertEqual(try Data(contentsOf: original), old)
            XCTAssertEqual(try Data(contentsOf: index), originalIndex)
            XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: dir.path).sorted(),
                           ["downloads.json", original.lastPathComponent])
            let reopened = DownloadStore(fetcher: fetcher, directory: dir)
            XCTAssertEqual(reopened.downloaded, [first])
            XCTAssertEqual(reopened.totalBytes, Int64(old.count))
        }

        let retry = DownloadStore(fetcher: fetcher, directory: dir)
        retry.download(second)
        try await wait { !retry.isQueued(second.ref) }
        let reopened = DownloadStore(fetcher: fetcher, directory: dir)
        XCTAssertEqual(reopened.downloaded, [second, first])
        XCTAssertEqual(reopened.totalBytes, Int64(old.count + new.count))
        XCTAssertEqual(try Data(contentsOf: original), old)
        let other = try XCTUnwrap(reopened.singleOutputAuthorization(ref: second.ref))
        XCTAssertNotEqual(other.url, original)
        XCTAssertEqual(try Data(contentsOf: other.url), new)
        reopened.remove(second.ref)
        XCTAssertEqual(try Data(contentsOf: original), old)
    }

    func testRestartBetweenRenameAndIndexIgnoresOrphan() async throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let original = try await seed(dir)
        let track = makeTrack("ym:2", "B")
        // Модель диска после прерывания процесса. Файл переименован, запись в индексе ещё старая.
        let stray = dir.appendingPathComponent(DownloadStore.fileName(ref: track.ref, ext: "mp3"))
        try Data("ID3".utf8).write(to: stray)
        let store = DownloadStore(fetcher: FakeFetcher(body: new), directory: dir)
        XCTAssertEqual(store.downloaded, [first])
        XCTAssertNil(store.localURL(track.ref))
        store.download(track)
        try await wait { store.isDownloaded(track.ref) }
        let url = try XCTUnwrap(store.localURL(track.ref))
        XCTAssertNotEqual(url, stray)
        XCTAssertEqual(try Data(contentsOf: url), new)
        XCTAssertEqual(try Data(contentsOf: original), old)
        // Обрезанный файл не даём плееру и не возвращаем в список при восстановлении.
        try Data("ID3".utf8).write(to: url)
        XCTAssertNil(store.localURL(track.ref))
        XCTAssertEqual(DownloadStore(fetcher: FakeFetcher(body: new), directory: dir).downloaded, [first])
    }

    func testEmptyOrInterruptedTransferNeverPublishes() async throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let original = try await seed(dir)
        let interrupted = DownloadStore(fetcher: InterruptedDownload(), directory: dir)
        let empty = DownloadStore(fetcher: FakeFetcher(body: Data()), directory: dir)
        for store in [empty, interrupted] {
            store.download(second)
            try await wait { !store.isQueued(second.ref) }
            XCTAssertTrue(store.isFailed(second.ref))
            XCTAssertEqual(store.downloaded, [first])
            XCTAssertEqual(try Data(contentsOf: original), old)
            XCTAssertFalse(try FileManager.default.contentsOfDirectory(atPath: dir.path).contains { $0.hasSuffix(".part") })
        }
    }

    func testCancelAtLastBytesAndRetryIgnoresLateSuccess() async throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let original = try await seed(dir)
        let delayed = LateDownload(body: new)
        let store = DownloadStore(fetcher: delayed, directory: dir)
        store.download(second)
        try await wait { await delayed.isWaiting }
        store.remove(second.ref)
        XCTAssertFalse(store.isQueued(second.ref))
        XCTAssertEqual(store.downloaded, [first])
        store.download(second)
        await delayed.finish()
        try await wait { store.isDownloaded(second.ref) }
        let calls = await delayed.calls
        XCTAssertEqual(calls, 2)
        XCTAssertNil(store.message)
        XCTAssertEqual(try Data(contentsOf: try XCTUnwrap(store.localURL(second.ref))), new)
        XCTAssertEqual(try Data(contentsOf: original), old)
        XCTAssertFalse(try FileManager.default.contentsOfDirectory(atPath: dir.path).contains { $0.hasSuffix(".part") })
    }

    func testDirectAndSegmentLengthRules() throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let part = dir.appendingPathComponent("body.part")
        try Data("ID3".utf8).write(to: part)
        func validate(_ code: Int, _ fields: [String: String], range: Bool = false) throws {
            let response = try XCTUnwrap(HTTPURLResponse(url: URL(string: "https://unit.invalid")!, statusCode: code,
                                                         httpVersion: "HTTP/1.1", headerFields: fields))
            try DownloadBody.validate(part, response: response, requestedRange: range)
        }
        XCTAssertThrowsError(try validate(200, ["Content-Length": "44"]))
        XCTAssertThrowsError(try validate(206, ["Content-Range": "bytes 0-2/44"]))
        XCTAssertThrowsError(try validate(404, [:]))
        XCTAssertNoThrow(try validate(206, ["Content-Range": "bytes 0-2/44"], range: true))
        XCTAssertNoThrow(try validate(206, ["Content-Range": "bytes 0-2/3"]))
        XCTAssertNoThrow(try validate(200, ["Content-Length": "3"]))
        XCTAssertNoThrow(try validate(200, ["Content-Length": "44", "Content-Encoding": "gzip"]))
        XCTAssertNoThrow(try validate(200, [:]))
    }
}

private struct InterruptedDownload: DownloadFetcher {
    func source(for track: Track) async throws -> DownloadSource {
        DownloadSource(url: URL(string: "https://unit.invalid")!, fileExtension: "mp3", quality: "MP3")
    }

    func fetch(_ url: URL, to destination: URL, progress: @escaping @Sendable (Double) -> Void) async throws {
        try Data("ID3".utf8).write(to: destination)
        progress(0.3)
        throw URLError(.networkConnectionLost)
    }
}

private actor LateDownload: DownloadFetcher {
    private let body: Data
    private(set) var calls = 0
    private var gate: CheckedContinuation<Void, Never>?
    var isWaiting: Bool { gate != nil }

    init(body: Data) { self.body = body }

    func source(for track: Track) async throws -> DownloadSource {
        DownloadSource(url: URL(string: "https://unit.invalid")!, fileExtension: "mp3", quality: "MP3")
    }

    func fetch(_ url: URL, to destination: URL, progress: @escaping @Sendable (Double) -> Void) async throws {
        calls += 1
        if calls == 1 {
            try Data("ID3 cancelled".utf8).write(to: destination)
            await withCheckedContinuation { gate = $0 }
        } else {
            try body.write(to: destination)
        }
        progress(1)
    }

    func finish() {
        gate?.resume()
        gate = nil
    }
}
