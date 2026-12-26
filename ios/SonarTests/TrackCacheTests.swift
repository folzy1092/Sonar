import XCTest
@testable import Sonar

// Кэш прослушанных треков (`storage.cache_tracks`) — порт `evict_in` из `windows/src-tauri/src/track_cache.rs`.

final class TrackCacheTests: XCTestCase {
    func testOnlyLabelsKnownLocalFormats() {
        XCTAssertEqual(TrackCache.quality(URL(fileURLWithPath: "/track.MP3")), "MP3")
        XCTAssertEqual(TrackCache.quality(URL(fileURLWithPath: "/track.m4a")), "AAC")
        XCTAssertEqual(TrackCache.quality(URL(fileURLWithPath: "/track")), "")
        XCTAssertEqual(TrackCache.quality(URL(fileURLWithPath: "/track.bin")), "")
    }

    private func file(_ key: String, _ bytes: Int64, _ t: TimeInterval) -> TrackCacheFile {
        TrackCacheFile(key: key, bytes: bytes, accessed: Date(timeIntervalSince1970: t))
    }

    func testEvictsOldestUnderLimit() {
        // как тест ПК `writer_finish_and_evict`: три файла по 100, лимит 200 — уходит самый старый
        let files = [file("c", 100, 1002), file("a", 100, 1000), file("b", 100, 1001)]
        XCTAssertEqual(TrackCachePlan.victims(files: files, limit: 200), ["a"])
        XCTAssertEqual(TrackCachePlan.victims(files: files, limit: 100), ["a", "b"])
        XCTAssertEqual(TrackCachePlan.victims(files: files, limit: 0), ["a", "b", "c"])
    }

    func testNothingUnderLimit() {
        let files = [file("a", 100, 1), file("b", 100, 2)]
        XCTAssertEqual(TrackCachePlan.victims(files: files, limit: 200), [])
        XCTAssertEqual(TrackCachePlan.victims(files: [], limit: 0), [])
    }

    func testRecentUseSavesFile() {
        // «a» недавно играл (время обновилось при чтении) — уходит «b»
        let files = [file("a", 100, 2000), file("b", 100, 1001), file("c", 100, 1002)]
        XCTAssertEqual(TrackCachePlan.victims(files: files, limit: 200), ["b"])
    }

    func testKeepIsNeverEvicted() {
        let files = [file("a", 100, 1), file("b", 100, 2), file("c", 100, 3)]
        XCTAssertEqual(TrackCachePlan.victims(files: files, limit: 100, keep: ["a"]), ["b", "c"])
    }

    func testDownloadedCopiesGoFirstAndDontCount() {
        // «b» уже скачан руками — копия в кэше лишняя: уходит первой и в сумму лимита не входит
        let files = [file("a", 100, 1), file("b", 100, 2), file("c", 100, 3)]
        XCTAssertEqual(TrackCachePlan.victims(files: files, limit: 200, downloaded: ["b"]), ["b"])
        XCTAssertEqual(TrackCachePlan.victims(files: files, limit: 100, downloaded: ["b"]), ["b", "a"])
    }

    func testVictimsAreOnlyCacheFiles() {
        // скачанного («Скачанное» лежит в другой папке) в списке файлов кэша нет — и среди жертв его не бывает
        let files = [file("a", 100, 1), file("b", 100, 2)]
        let doomed = TrackCachePlan.victims(files: files, limit: 0, downloaded: ["downloaded-only", "a"])
        XCTAssertTrue(Set(doomed).isSubset(of: ["a", "b"]))
    }

    func testStableOrderOnEqualTime() {
        let files = [file("b", 100, 5), file("a", 100, 5), file("c", 100, 5)]
        XCTAssertEqual(TrackCachePlan.victims(files: files, limit: 100), ["a", "b"])
    }

    func testLimitBytes() {
        XCTAssertEqual(TrackCachePlan.limitBytes(mb: 2048), 2048 * 1_048_576)
        XCTAssertEqual(TrackCachePlan.limitBytes(mb: 1), 64 * 1_048_576, "меньше 64 МБ не бывает, как на ПК")
        XCTAssertEqual(TrackCachePlan.limitOptions, [512, 1024, 2048, 5120, 10240])
    }

    func testHeardFully() {
        XCTAssertTrue(TrackCachePlan.heardFully(listenedMs: 190_000, durationMs: 200_000))
        XCTAssertTrue(TrackCachePlan.heardFully(listenedMs: 180_000, durationMs: 200_000))
        XCTAssertFalse(TrackCachePlan.heardFully(listenedMs: 100_000, durationMs: 200_000))
        XCTAssertFalse(TrackCachePlan.heardFully(listenedMs: 100_000, durationMs: 0), "длительность неизвестна")
    }

    func testKeyMatchesDownloadFileName() {
        XCTAssertEqual(TrackCachePlan.key("sc:12/3"), "sc_12_3")
        XCTAssertEqual(TrackCachePlan.key("ym:1-2_3"), "ym_1-2_3")
    }

    // MARK: - Диск

    private func makeDirectory() throws -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("trackcache-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: url) }
        return url
    }

    private func write(_ name: String, bytes: Int, at directory: URL, modified: TimeInterval) throws {
        let url = directory.appendingPathComponent(name)
        try Data(count: bytes).write(to: url)
        try FileManager.default.setAttributes([.modificationDate: Date(timeIntervalSince1970: modified)], ofItemAtPath: url.path)
    }

    func testEvictOnDiskKeepsDownloadsFolder() async throws {
        let root = try makeDirectory()
        let cache = root.appendingPathComponent("TrackCache", isDirectory: true)
        let downloads = root.appendingPathComponent("Downloads", isDirectory: true)
        try FileManager.default.createDirectory(at: cache, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: downloads, withIntermediateDirectories: true)
        try write("a.mp3", bytes: 100, at: cache, modified: 1000)
        try write("b.mp3", bytes: 100, at: cache, modified: 1001)
        try write("c.mp3", bytes: 100, at: cache, modified: 1002)
        try write("a.mp3", bytes: 100, at: downloads, modified: 1)

        let actor = TrackCache(directory: cache, fetcher: NoFetch())
        XCTAssertNotNil(actor.localURL("c"))
        await actor.evict(limitBytes: 200)

        XCTAssertNil(actor.localURL("a"), "самый старый вытеснен")
        XCTAssertNotNil(actor.localURL("b"))
        XCTAssertNotNil(actor.localURL("c"))
        XCTAssertTrue(FileManager.default.fileExists(atPath: downloads.appendingPathComponent("a.mp3").path), "«Скачанное» не тронуто")
        let usage = await actor.usage()
        XCTAssertEqual(usage, TrackCacheUsage(count: 2, bytes: 200))

        await actor.clear()
        XCTAssertNil(actor.localURL("b"))
        let empty = await actor.usage()
        XCTAssertEqual(empty, TrackCacheUsage())
        XCTAssertTrue(FileManager.default.fileExists(atPath: downloads.appendingPathComponent("a.mp3").path), "«Очистить» не трогает скачанное")
    }

    func testStaleStartedPartIsRemoved() throws {
        let cache = try makeDirectory()
        try write("x.part", bytes: 10, at: cache, modified: 1)
        _ = TrackCache(directory: cache, fetcher: NoFetch())
        XCTAssertFalse(FileManager.default.fileExists(atPath: cache.appendingPathComponent("x.part").path))
    }

    func testSynchronousUseDuringUnlinkProtectsRemainingFilesFromClearAndEvict() async throws {
        for manual in [true, false] {
            let directory = try makeDirectory()
            let keys = ["a", "b", "c", "d"]
            for key in keys { try write(key + ".mp3", bytes: 80, at: directory, modified: 100) }
            let cache = TrackCache(directory: directory, fetcher: NoFetch(), erase: { cache, file in
                // Актор занят удалением первой записи. Плеер берёт остальные прямо сейчас, до touch.
                let reserved = file.deletingPathExtension().lastPathComponent
                XCTAssertNil(cache.use(reserved), "после начала удаления плеер не должен получить URL")
                for key in keys where key != reserved { _ = cache.use(key) }
                try FileManager.default.removeItem(at: file)
            })
            if manual {
                let preview = await cache.preview()
                XCTAssertEqual(preview.bytes, 320)
                let removed = await cache.clear(preview)
                XCTAssertEqual(removed, 80)
            } else {
                await cache.evict(limitBytes: 0)
            }
            XCTAssertEqual(keys.filter { cache.localURL($0) != nil }.count, 3)
        }
    }

    func testUseReservationCoversAllAliasesAndSurvivesDelayedTouch() throws {
        let index = TrackCacheIndex()
        let group: Set<String> = ["a", "b"]
        index.replace(["a": "a.mp3", "b": "b.mp3"])
        let preview = index.checkpoint
        let early = try XCTUnwrap(index.use("b"))
        let latest = try XCTUnwrap(index.use("b"))
        index.finishTouch("b", revision: early.revision)
        XCTAssertFalse(index.reserve(group, through: index.checkpoint), "обновление времени ещё в очереди")
        index.finishTouch("b", revision: latest.revision)
        XCTAssertFalse(index.reserve(group, through: preview), "плеер взял второе имя после оценки")
        XCTAssertTrue(index.reserve(group, through: index.checkpoint))
        XCTAssertNil(index.use("a"))
        XCTAssertNil(index.use("b"))
        index.release(group)
        XCTAssertEqual(index.get("a"), "a.mp3")
    }

    func testFailedUnlinkReleasesReservation() async throws {
        let directory = try makeDirectory()
        try write("a.mp3", bytes: 40, at: directory, modified: 10)
        let cache = TrackCache(directory: directory, fetcher: NoFetch(), erase: { _, _ in throw POSIXError(.EACCES) })
        let removed = await cache.clear()
        XCTAssertEqual(removed, 0)
        XCTAssertNotNil(cache.use("a"))
    }

    @MainActor
    func testCleanupDeduplicatesHardLinksAndRechecksPinsAndFileIdentity() async throws {
        let root = try makeDirectory()
        let cache = root.appendingPathComponent("TrackCache", isDirectory: true)
        let downloads = root.appendingPathComponent("Downloads", isDirectory: true)
        let files = FileManager.default
        for dir in [cache, downloads] { try files.createDirectory(at: dir, withIntermediateDirectories: true) }
        for (i, name) in ["current", "next", "analysis", "later", "swap", "free", "pinned"].enumerated() {
            try write(name + ".mp3", bytes: 100, at: cache, modified: Double(i))
        }
        try files.linkItem(at: cache.appendingPathComponent("free.mp3"), to: cache.appendingPathComponent("alias.mp3"))
        try files.linkItem(at: cache.appendingPathComponent("pinned.mp3"), to: downloads.appendingPathComponent("pinned.mp3"))
        try files.createSymbolicLink(at: cache.appendingPathComponent("symlink.mp3"),
                                     withDestinationURL: downloads.appendingPathComponent("pinned.mp3"))
        var usage = StorageFileMap()
        XCTAssertEqual(usage.folder(downloads).bytes, 100)
        XCTAssertEqual(usage.folder(cache).bytes, 600, "две жёсткие ссылки и символьная не прибавляют байты")
        let pins = TrackCachePins()
        pins.keys = ["current", "next", "analysis"]
        let actor = TrackCache(directory: cache, fetcher: NoFetch(), protectedKeys: { pins.keys })
        XCTAssertNil(actor.localURL("symlink"))
        try write("loading.part", bytes: 30, at: cache, modified: 10)
        let before = await actor.usage()
        XCTAssertEqual(before, TrackCacheUsage(count: 7, bytes: 700))
        let plan = await actor.preview()
        XCTAssertEqual(plan.bytes, 300, "later, swap и один физический free")
        pins.keys.insert("later")
        let changed = cache.appendingPathComponent("swap.mp3")
        try Data(repeating: 1, count: 100).write(to: changed, options: .atomic)
        try write("fresh.mp3", bytes: 90, at: cache, modified: 11)
        let removed = await actor.clear(plan)
        XCTAssertEqual(removed, 100)
        for key in ["current", "next", "analysis", "later", "swap", "pinned"] {
            XCTAssertNotNil(actor.localURL(key), key)
        }
        XCTAssertTrue(files.fileExists(atPath: cache.appendingPathComponent("loading.part").path))
        XCTAssertTrue(files.fileExists(atPath: cache.appendingPathComponent("fresh.mp3").path))
        XCTAssertNil(actor.localURL("free"))
        XCTAssertNil(actor.localURL("alias"))
        let after = await actor.usage()
        XCTAssertEqual(after.bytes, before.bytes + 90 - removed)
        let repeated = await actor.clear(plan)
        XCTAssertEqual(repeated, 0)
        await actor.evict(limitBytes: 0)
        for key in pins.keys { XCTAssertNotNil(actor.localURL(key)) }
        XCTAssertEqual(try Data(contentsOf: downloads.appendingPathComponent("pinned.mp3")).count, 100)
    }
}

@MainActor
private final class TrackCachePins {
    var keys: Set<String> = []
}

/// Без сети: кэш пишется только из `store`, эти тесты его не зовут.
private struct NoFetch: DownloadFetcher {
    func source(for track: Track) async throws -> DownloadSource { throw ServiceError(message: "нет сети") }
    func fetch(_ url: URL, to destination: URL, progress: @escaping @Sendable (Double) -> Void) async throws {}
}
