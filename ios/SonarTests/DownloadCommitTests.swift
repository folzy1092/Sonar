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

    #if os(macOS)
    func testProcessExitOnEitherSideOfRename() async throws {
        let env = ProcessInfo.processInfo.environment
        if let path = env["SONAR_TEST_SWIFT_RENAME"] {
            let dir = URL(fileURLWithPath: path)
            let after = env["SONAR_TEST_SWIFT_STAGE"] == "after"
            let io = DownloadStore.CommitIO(move: { part, final in
                if after { try FileManager.default.moveItem(at: part, to: final) }
                Darwin._exit(72)
            })
            let store = DownloadStore(fetcher: FakeFetcher(body: new), directory: dir, commitIO: io)
            store.download(second)
            try await wait { !store.isQueued(second.ref) }
            XCTFail("Точка переноса не достигнута")
            return
        }
        for stage in ["before", "after"] {
            let dir = tempDirectory()
            defer { try? FileManager.default.removeItem(at: dir) }
            let original = try await seed(dir)
            let process = Process()
            process.executableURL = URL(fileURLWithPath: "/usr/bin/xcrun")
            process.arguments = ["xctest", "-XCTest", "SonarTests.DownloadCommitTests/testProcessExitOnEitherSideOfRename",
                                 Bundle(for: DownloadCommitTests.self).bundlePath]
            process.environment = env.merging(["SONAR_TEST_SWIFT_RENAME": dir.path, "SONAR_TEST_SWIFT_STAGE": stage]) { _, new in new }
            try process.run()
            process.waitUntilExit()
            XCTAssertEqual(process.terminationStatus, 72)
            let cold = DownloadStore(fetcher: FakeFetcher(body: new), directory: dir)
            XCTAssertEqual(cold.downloaded, [first])
            XCTAssertNil(cold.localURL(second.ref))
            XCTAssertEqual(try Data(contentsOf: original), old)
        }
    }
    #endif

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

    func testOutOfSpaceStopsTheBatchAndReturnsOnlyMissingSongsWithoutUnpausing() async throws {
        let root = tempDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let previous = try await seed(root)
        let cause = NSError(domain: NSCocoaErrorDomain, code: NSFileWriteUnknownError,
                            userInfo: [NSUnderlyingErrorKey: POSIXError(.ENOSPC)])
        XCTAssertTrue(DownloadStore.diskFull(cause))
        XCTAssertTrue(DownloadStore.diskFull(CocoaError(.fileWriteOutOfSpace)))
        XCTAssertFalse(DownloadStore.diskFull(POSIXError(.EACCES)))
        XCTAssertFalse(DownloadStore.diskFull(URLError(.notConnectedToInternet)))
        let full = root.appendingPathComponent("full")
        try Data([1]).write(to: full)
        let io = DownloadStore.CommitIO(writeIndex: { bytes, url in
            if FileManager.default.fileExists(atPath: full.path) { throw cause }
            try bytes.write(to: url, options: .atomic)
        })
        let store = DownloadStore(fetcher: FakeFetcher(body: new), directory: root, commitIO: io)
        store.fetchesCovers = false
        store.scheduling = { (true, nil) }
        let last = makeTrack("sc:last", "Last")
        store.download(first)
        store.download(second)
        store.download(last)
        try await wait { store.isFailed(self.second.ref) }
        XCTAssertEqual(Set(store.noSpace.keys), [second.ref])
        XCTAssertTrue(store.isQueued(last.ref))
        XCTAssertEqual(store.message, t("Не хватает места для загрузки"))
        XCTAssertNil(store.localURL(second.ref))
        XCTAssertEqual(try Data(contentsOf: previous), old)
        store.resume()
        store.audioWaiting(true)
        store.audioWaiting(false)
        XCTAssertEqual(store.downloaded, [first])
        store.setPaused(true)
        try FileManager.default.removeItem(at: full)
        store.retryAfterCleanup()
        store.resume()
        XCTAssertTrue(store.paused)
        XCTAssertEqual(Set(store.progress.keys), [second.ref, last.ref])
        XCTAssertEqual(store.downloaded, [first])
        store.setPaused(false)
        try await wait { store.progress.isEmpty }
        XCTAssertEqual(store.downloaded, [last, second, first])
        XCTAssertTrue(store.noSpace.isEmpty)
        XCTAssertEqual(try Data(contentsOf: previous), old)
    }

    func testAdoptionClearsDiskErrorAndResumesOnlyRemainingTracks() async throws {
        let root = tempDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let full = root.appendingPathComponent("full")
        try Data([1]).write(to: full)
        let io = DownloadStore.CommitIO(writeIndex: { bytes, url in
            if FileManager.default.fileExists(atPath: full.path) { throw POSIXError(.ENOSPC) }
            try bytes.write(to: url, options: .atomic)
        })
        let store = DownloadStore(fetcher: FakeFetcher(body: new), directory: root, commitIO: io)
        store.fetchesCovers = false
        store.scheduling = { (true, nil) }
        store.download(first)
        store.download(second)
        try await wait { store.isFailed(self.first.ref) }
        XCTAssertTrue(store.isQueued(second.ref))
        try FileManager.default.removeItem(at: full)
        let part = root.appendingPathComponent("adopt.part")
        try old.write(to: part)
        try await store.adopt(first, part: part, mime: "audio/mpeg", quality: "PC")
        XCTAssertTrue(store.noSpace.isEmpty)
        XCTAssertFalse(store.isFailed(first.ref))
        try await wait { store.progress.isEmpty }
        XCTAssertEqual(try Data(contentsOf: XCTUnwrap(store.localURL(first.ref))), old)
        XCTAssertEqual(try Data(contentsOf: XCTUnwrap(store.localURL(second.ref))), new)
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

    func testBatchRemovalRequiresTheReviewedCopy() async throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let original = try await seed(dir)
        let store = DownloadStore(fetcher: FakeFetcher(body: new), directory: dir)
        let stamp = try XCTUnwrap(AudioFileStamp(path: original.path))
        let replacement = Data(repeating: 1, count: old.count)
        try replacement.write(to: original, options: .atomic)
        XCTAssertFalse(store.removeVerified(first.ref, stamp: stamp))
        XCTAssertEqual(try Data(contentsOf: original), replacement)
        XCTAssertTrue(store.isDownloaded(first.ref))
        let current = try XCTUnwrap(AudioFileStamp(path: original.path))
        XCTAssertTrue(store.removeVerified(first.ref, stamp: current))
        XCTAssertFalse(FileManager.default.fileExists(atPath: original.path))
        let restarted = DownloadStore(fetcher: FakeFetcher(body: new), directory: dir)
        XCTAssertFalse(restarted.isDownloaded(first.ref))
    }

    func testStorageStatusRequiresAReadableFileAndRetryReplacesStaleRow() async throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let original = try await seed(dir)
        let temporary = dir.appendingPathComponent("cache.mp3")
        let prepared = dir.appendingPathComponent("prepared.mp3")
        let alias = dir.appendingPathComponent("alias.mp3")
        try new.write(to: temporary)
        try new.write(to: prepared)
        try FileManager.default.createSymbolicLink(at: alias, withDestinationURL: prepared)
        let store = DownloadStore(fetcher: FakeFetcher(body: new), directory: dir)
        func status() -> StoredAudio {
            StoredAudio.status(downloaded: store.localURL(first.ref), temporary: [alias, temporary], prepared: prepared)
        }
        XCTAssertEqual(status(), .downloaded)
        try Data("ID3".utf8).write(to: original)
        XCTAssertEqual(status(), .temporary)
        try Data().write(to: temporary)
        XCTAssertEqual(status(), .prepared)
        try FileManager.default.removeItem(at: prepared)
        XCTAssertEqual(status(), .online)
        XCTAssertFalse(StoredAudio.readable(URL(string: "https://unit.invalid/song.mp3")))
        XCTAssertFalse(StoredAudio.readable(dir))
        store.download(first)
        try await wait { !store.isQueued(first.ref) }
        let restored = DownloadStore(fetcher: FakeFetcher(body: new), directory: dir)
        XCTAssertEqual(restored.downloaded, [first])
        XCTAssertEqual(try Data(contentsOf: try XCTUnwrap(restored.localURL(first.ref))), new)
    }

    func testOfflineThenImmediateReconnectAtLastBytesIgnoresLateSuccess() async throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let original = try await seed(dir)
        let delayed = LateDownload(body: new)
        let store = DownloadStore(fetcher: delayed, directory: dir)
        store.download(second)
        try await wait { await delayed.isWaiting }
        store.suspendForOffline()
        store.resume()
        XCTAssertTrue(store.isQueued(second.ref))
        XCTAssertEqual(store.downloaded, [first])
        await delayed.finish()
        try await wait { store.isDownloaded(second.ref) }
        let calls = await delayed.calls
        XCTAssertEqual(calls, 2)
        XCTAssertNil(store.message)
        XCTAssertEqual(try Data(contentsOf: try XCTUnwrap(store.localURL(second.ref))), new)
        XCTAssertEqual(try Data(contentsOf: original), old)
        XCTAssertFalse(try FileManager.default.contentsOfDirectory(atPath: dir.path).contains { $0.hasSuffix(".part") })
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

    func testAnalysisByteBudgetWithUnknownAndAdvertisedLength() {
        XCTAssertTrue(DownloadBody.withinLimit(nil, received: 65, expected: 80))
        XCTAssertTrue(DownloadBody.withinLimit(64, received: 64, expected: -1))
        XCTAssertFalse(DownloadBody.withinLimit(64, received: 65, expected: -1))
        XCTAssertFalse(DownloadBody.withinLimit(64, received: 1, expected: 65))
        XCTAssertTrue(DownloadBody.withinLimit(64, received: 64, expected: 64))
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

    #if SONAR_DOWNLOAD_SCALE
    /// O08. Отдельный прогон на macOS с --large, только в новом временном каталоге.
    func testRestoreFiftyThousandPhysicalFiles() throws {
        let root = tempDirectory()
        let files = FileManager.default
        defer { try? files.removeItem(at: root) }
        let dir = root.appendingPathComponent("downloads", isDirectory: true)
        let detached = root.appendingPathComponent("unavailable", isDirectory: true)
        try files.createDirectory(at: dir, withIntermediateDirectories: false)
        let index = dir.appendingPathComponent("downloads.json")
        let fetcher = FakeFetcher(body: Data())
        let count = 50_000
        let data: Data = try {
            var entries = [DownloadStore.Entry]()
            entries.reserveCapacity(count)
            for number in 0..<count {
                let track = makeTrack("ym:\(number)", "A")
                let name = DownloadStore.fileName(ref: track.ref, ext: "mp3")
                try old.write(to: dir.appendingPathComponent(name))
                entries.append(.init(track: track, file: name, quality: "MP3", bytes: Int64(old.count)))
            }
            return try JSONEncoder().encode(entries)
        }()
        try data.write(to: index, options: .atomic)
        let start = ContinuousClock.now
        do {
            let store = DownloadStore(fetcher: fetcher, directory: dir)
            print("O08 physical=\(count) restored=\(store.downloaded.count) index=\(data.count) elapsed=\(ContinuousClock.now - start)")
            XCTAssertEqual(store.downloaded.count, count)
            XCTAssertEqual(store.totalBytes, Int64(count * old.count))
            XCTAssertTrue(store.downloaded.enumerated().allSatisfy { $0.element.ref == "ym:\($0.offset)" })
            for i in [0, count / 2, count - 1] {
                let file = try XCTUnwrap(store.singleOutputAuthorization(ref: "ym:\(i)"))
                XCTAssertEqual(try Data(contentsOf: file.url), old)
            }
        }
        // Точка монтирования временно пропала. Одно чтение не изменяет каталог и индекс.
        try files.moveItem(at: dir, to: detached)
        XCTAssertTrue(DownloadStore(fetcher: fetcher, directory: dir).downloaded.isEmpty)
        XCTAssertFalse(files.fileExists(atPath: dir.path))
        try files.moveItem(at: detached, to: dir)
        try files.removeItem(at: dir.appendingPathComponent("ym_7.mp3"))
        try Data("ID3".utf8).write(to: dir.appendingPathComponent("ym_8.mp3"))
        try old.write(to: dir.appendingPathComponent("ym_other.part"))
        let reopened = DownloadStore(fetcher: fetcher, directory: dir)
        XCTAssertEqual(reopened.downloaded.count, count - 2)
        XCTAssertNil(reopened.localURL("ym:7"))
        XCTAssertNil(reopened.localURL("ym:8"))
        XCTAssertEqual(try Data(contentsOf: index), data)
        print("O08 restoredAfterMissingAndShort=\(reopened.downloaded.count) indexUnchanged=true")
    }
    #endif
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
