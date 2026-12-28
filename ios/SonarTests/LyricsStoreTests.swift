import Foundation
import XCTest
@testable import Sonar

/// Источник текстов без сети: ответы задаются заранее, вызовы считаются.
final class FakeLyricsProvider: LyricsProviding, @unchecked Sendable {
    private let lock = NSLock()
    var byTitle: [String: Lyrics] = [:]
    var annotations: [LyricsAnnotation] = []
    var failFind = false
    var onFind: (@Sendable (LyricsQuery) async throws -> Lyrics?)?
    var translation: (lines: [String], source: String)?
    private var counts: [String: Int] = [:]

    func calls(_ name: String) -> Int {
        lock.lock()
        defer { lock.unlock() }
        return counts[name] ?? 0
    }

    private func hit(_ name: String) {
        lock.lock()
        counts[name, default: 0] += 1
        lock.unlock()
    }

    func find(_ query: LyricsQuery) async throws -> Lyrics? {
        hit("find")
        if let onFind { return try await onFind(query) }
        if failFind { throw LyricsSourceError(status: 503, message: "нет сети") }
        return byTitle[query.title]
    }

    func annotations(_ query: LyricsQuery) async throws -> [LyricsAnnotation] {
        hit("annotations")
        return annotations
    }

    func translate(_ lines: [String], to language: String) async throws -> (lines: [String], source: String) {
        hit("translate")
        guard let translation else { throw LyricsSourceError(status: 500, message: "нет") }
        return translation
    }
}

private actor LyricsReloadGate {
    private var released = false
    private var waiter: CheckedContinuation<Void, Never>?
    private(set) var started = false

    func waitForResult(_ result: Lyrics) async -> Lyrics {
        started = true
        if !released {
            await withCheckedContinuation { waiter = $0 }
        }
        return result
    }

    func release() {
        released = true
        waiter?.resume()
        waiter = nil
    }
}

@MainActor
final class LyricsStoreTests: XCTestCase {
    func testVersionSelectionIsReversibleAndScopedToAccount() async {
        let dir = tempDirectory()
        let provider = FakeLyricsProvider()
        let track = makeTrack("ym:7", "A")
        provider.byTitle[track.title] = sample(["automatic"])
        let first = makeStore(provider, dir: dir, accountID: { "one" })
        await first.load(for: track)
        let file = first.editionFile(track.ref)
        let version = Lrclib.Edition(title: "Live", duration: nil, lyrics: sample(["picked"]), warnings: [])
        let selected = await first.choose(version, for: track, file: file)
        XCTAssertTrue(selected)
        let second = makeStore(provider, dir: dir, accountID: { "one" })
        await second.load(for: track)
        XCTAssertEqual(second.original, version.lyrics)
        let other = makeStore(provider, dir: dir, accountID: { "two" })
        await other.load(for: track)
        XCTAssertNil(other.manual)
        let stale = await other.choose(nil, for: track, file: file)
        XCTAssertFalse(stale)
        let cleared = await second.choose(nil, for: track, file: file)
        XCTAssertTrue(cleared)
        XCTAssertEqual(second.original, sample(["automatic"]))
    }

    func testTwoMarksPersistWithoutChangingSourceAndReset() async throws {
        let dir = tempDirectory()
        let provider = FakeLyricsProvider()
        let lines = [0.0, 10, 60, 110, 160].enumerated().map { i, time in
            LyricLine(id: i, start: time, end: time + 4, text: String(i),
                      words: [LyricWord(start: time + 1, end: time + 3, text: "A")])
        }
        let source = Lyrics(lines: lines, synced: true, source: "test")
        provider.byTitle["Song ym:7"] = source
        let track = makeTrack("ym:7", "A")
        let store = makeStore(provider, dir: dir)
        await store.load(for: track)
        store.setOffset(0.5, for: track.ref)
        let first = LyricMark(line: 1, at: 12)
        XCTAssertFalse(store.calibrate(.init(first: first, last: first), for: track.ref, expected: source))
        XCTAssertTrue(store.calibrate(.init(first: first, last: .init(line: 3, at: 114)), for: track.ref, expected: source))
        let second = makeStore(provider, dir: dir)
        await second.load(for: track)
        XCTAssertEqual(second.offset(for: track.ref), 0)
        let result = try XCTUnwrap(second.lyrics)
        for (index, time) in [1.8, 12, 63, 114, 165].enumerated() {
            XCTAssertEqual(result.lines[index].start, time, accuracy: 0.00001)
        }
        XCTAssertEqual(result.lines[2].words[0].end, 66.06, accuracy: 0.00001)
        XCTAssertEqual(second.loadedVocals(track.ref)?.lyrics, result)
        let other = makeStore(provider, dir: dir, accountID: { "other" })
        await other.load(for: track)
        XCTAssertEqual(other.lyrics, source)
        XCTAssertTrue(second.calibrate(nil, for: track.ref, expected: source))
        XCTAssertEqual(second.lyrics, source)
        let finalStore = makeStore(provider, dir: dir)
        await finalStore.load(for: track)
        XCTAssertEqual(finalStore.lyrics, source)
    }

    private func sample(_ texts: [String] = ["Раз", "", "Два"]) -> Lyrics {
        Lyrics(lines: texts.enumerated().map { i, t in LyricLine(id: 0, start: Double(i), end: Double(i + 1), text: t, words: []) },
               synced: true, source: "lrclib")
    }

    private func makeStore(_ provider: FakeLyricsProvider, dir: URL, liked: Set<String> = [],
                           accountID: @escaping @MainActor () -> String? = { nil }) -> LyricsStore {
        let settings = SettingsStore(storage: UserDefaults(suiteName: "lyrics-\(UUID().uuidString)")!)
        return LyricsStore(provider: provider, cache: LyricsCache(directory: dir.appendingPathComponent("cache")),
                           pinned: LyricsCache(directory: dir.appendingPathComponent("pinned")),
                           offsetsFile: dir.appendingPathComponent("offsets.json"), settings: settings, isLiked: { liked.contains($0) },
                           accountID: accountID)
    }

    /// Скачанный трек: текст рядом, переживает чистку кэша и в офлайне берётся без сети.
    func testPinnedLyricsServeOffline() async {
        let dir = tempDirectory()
        let provider = FakeLyricsProvider()
        provider.byTitle["Song ym:7"] = sample()
        let track = makeTrack("ym:7", "A")
        await makeStore(provider, dir: dir).pin(track)
        try? FileManager.default.removeItem(at: dir.appendingPathComponent("cache"))

        OfflineFlag.set(true)
        defer { OfflineFlag.set(false) }
        provider.failFind = true
        let offline = makeStore(provider, dir: dir)
        await offline.load(for: track)
        XCTAssertEqual(offline.lyrics?.lines.map(\.text), ["Раз", "", "Два"])
        XCTAssertEqual(provider.calls("find"), 1, "в офлайне — только с телефона")

        offline.unpin(track.ref)
        let after = makeStore(provider, dir: dir)
        await after.load(for: track)
        XCTAssertNil(after.lyrics)
    }

    func testBlendReadsBothLoadedTracksWithoutInvalidatingA() async throws {
        let provider = FakeLyricsProvider()
        let store = makeStore(provider, dir: tempDirectory())
        let a = makeTrack("sc:1", "A"), b = makeTrack("sc:2", "B")
        provider.byTitle[a.title] = sample(Array(repeating: "Тестовая строка", count: 9))
        provider.byTitle[b.title] = sample(Array(repeating: "Вторая строка", count: 9))
        await store.load(for: b)
        await store.load(for: a)
        let calls = provider.calls("find")
        let left = try XCTUnwrap(store.blendVocals(a.ref, durationMs: 10_000))
        let right = try XCTUnwrap(store.blendVocals(b.ref, durationMs: 10_000))
        XCTAssertNotEqual(left.revision, right.revision)
        XCTAssertEqual(store.blendVocals(a.ref, durationMs: 10_000), left)
        XCTAssertNil(store.blendVocals("sc:3", durationMs: 10_000))
        XCTAssertEqual(provider.calls("find"), calls)
    }

    func testLoadUsesMemoryThenCache() async {
        let dir = tempDirectory()
        let provider = FakeLyricsProvider()
        provider.byTitle["Song sc:1"] = sample()
        let track = makeTrack("sc:1", "A")
        let store = makeStore(provider, dir: dir)
        await store.load(for: track)
        XCTAssertEqual(store.trackRef, "sc:1")
        XCTAssertEqual(store.lyrics?.lines.map(\.text), ["Раз", "", "Два"])
        XCTAssertFalse(store.loading)
        XCTAssertNil(store.failed)
        await store.load(for: track) // тот же трек — из памяти
        XCTAssertEqual(provider.calls("find"), 1)

        // новый запуск: память пустая, текст — из кэша на телефоне
        let again = makeStore(provider, dir: dir)
        await again.load(for: track)
        XCTAssertEqual(again.lyrics, store.lyrics)
        XCTAssertEqual(provider.calls("find"), 1)

        // «Найти заново» — мимо кэша
        provider.byTitle["Song sc:1"] = sample(["Новый"])
        await again.reload(for: track)
        XCTAssertEqual(again.lyrics?.lines.map(\.text), ["Новый"])
        XCTAssertEqual(provider.calls("find"), 2)
    }

    func testReloadMissOrErrorKeepsVisibleAndCachedText() async {
        let dir = tempDirectory()
        let provider = FakeLyricsProvider()
        let store = makeStore(provider, dir: dir)
        let track = makeTrack("sc:10", "Fixture")
        let old = sample(["Старая тестовая строка"])
        provider.byTitle[track.title] = old
        await store.load(for: track)
        store.mode = .lines
        store.setOffset(1.5, for: track.ref)
        let disk = LyricsCache(directory: dir.appendingPathComponent("cache"))
        let before = try? Data(contentsOf: disk.file(for: track.ref))

        provider.byTitle[track.title] = nil
        await store.reload(for: track)
        XCTAssertEqual(store.lyrics, old)
        XCTAssertNil(store.failed)
        XCTAssertEqual(try? Data(contentsOf: disk.file(for: track.ref)), before)

        provider.onFind = { _ in throw LyricsSourceError(status: 401, message: "fixture") }
        await store.reload(for: track)
        XCTAssertEqual(store.lyrics, old)
        XCTAssertNil(store.failed)
        XCTAssertFalse(store.loading)
        XCTAssertEqual(store.mode, .lines)
        XCTAssertEqual(store.offset(for: track.ref), 1.5)
        XCTAssertEqual(try? Data(contentsOf: disk.file(for: track.ref)), before)

        await makeStore(provider, dir: dir).load(for: track)
        XCTAssertEqual(provider.calls("find"), 3, "положительный кэш сохранился между запусками")
    }

    func testReloadReallySearchesPastDownloadedTextAndUpgradesToSynced() async {
        let dir = tempDirectory()
        let provider = FakeLyricsProvider()
        let store = makeStore(provider, dir: dir)
        let track = makeTrack("sc:11", "Fixture")
        let old = Lyrics(lines: sample(["Тест без тайминга"]).lines, synced: false, source: Lyrics.genius)
        provider.byTitle[track.title] = old
        await store.pin(track)
        try? FileManager.default.removeItem(at: dir.appendingPathComponent("cache"))
        await store.load(for: track)

        let fresh = sample(["Тест с таймингом"])
        provider.byTitle[track.title] = fresh
        await store.reload(for: track)
        XCTAssertEqual(provider.calls("find"), 2)
        XCTAssertEqual(store.lyrics, fresh)
        let pinned = LyricsCache(directory: dir.appendingPathComponent("pinned"))
        XCTAssertEqual(pinned.snapshot(track.ref), fresh)

        provider.byTitle[track.title] = old
        await store.reload(for: track)
        XCTAssertEqual(store.lyrics, fresh, "не заменяем синхронный текст на обычный при промахе лучшего источника")
        XCTAssertEqual(pinned.snapshot(track.ref), fresh)
    }

    func testReloadDoesNotOverwriteOwnOrUnknownSource() async {
        for protectedSource in [LyricsServer.source, "fixture-import"] {
            let dir = tempDirectory()
            let provider = FakeLyricsProvider()
            let store = makeStore(provider, dir: dir)
            let track = makeTrack("sc:12", "Fixture")
            let old = Lyrics(lines: sample(["Своя тестовая строка"]).lines, synced: false, source: protectedSource)
            provider.byTitle[track.title] = old
            await store.load(for: track)

            provider.byTitle[track.title] = sample(["Внешняя тестовая строка"])
            await store.reload(for: track)
            XCTAssertEqual(store.lyrics, old)
            let disk = LyricsCache(directory: dir.appendingPathComponent("cache"))
            XCTAssertEqual(disk.snapshot(track.ref), old)
        }
    }

    func testReloadDoesNotDropTimingEvenForSonarToSonarUpdate() async {
        let dir = tempDirectory()
        let provider = FakeLyricsProvider()
        let store = makeStore(provider, dir: dir)
        let track = makeTrack("sc:15", "Fixture")
        let synced = Lyrics(lines: sample(["Свой текст со временем"]).lines, synced: true, source: LyricsServer.source)
        provider.byTitle[track.title] = synced
        await store.load(for: track)
        provider.byTitle[track.title] = Lyrics(lines: sample(["Свой текст без времени"]).lines, synced: false, source: LyricsServer.source)
        await store.reload(for: track)
        XCTAssertEqual(store.lyrics, synced)

        let corrected = Lyrics(lines: sample(["Своя исправленная строка"]).lines, synced: true, source: LyricsServer.source)
        provider.byTitle[track.title] = corrected
        await store.reload(for: track)
        XCTAssertEqual(store.lyrics, corrected)
    }

    func testReloadPreservesWordTimingInViewAndPositiveCache() async {
        let dir = tempDirectory()
        let track = makeTrack("sc:16", "Fixture")
        let provider = FakeLyricsProvider()
        let store = makeStore(provider, dir: dir)
        let plainLine = LyricLine(id: 0, start: 1, end: 2, text: "Тестовая строка", words: [])
        var timedLine = plainLine
        timedLine.words = [LyricWord(start: 1, end: 1.5, text: "Тестовая", spaceAfter: true),
                           LyricWord(start: 1.5, end: 2, text: "строка", spaceAfter: false)]
        let timed = Lyrics(lines: [timedLine], synced: true, source: LyricsServer.source)
        let lineOnly = Lyrics(lines: [plainLine], synced: true, source: LyricsServer.source)
        XCTAssertTrue(timed.wordSynced)
        XCTAssertFalse(lineOnly.wordSynced)

        provider.byTitle[track.title] = timed
        await store.load(for: track)
        provider.byTitle[track.title] = lineOnly
        await store.reload(for: track)

        XCTAssertEqual(provider.calls("find"), 2)
        XCTAssertEqual(store.lyrics, timed)
        XCTAssertNil(store.failed)
        let disk = LyricsCache(directory: dir.appendingPathComponent("cache"))
        XCTAssertEqual(disk.snapshot(track.ref), timed)
    }

    func testReloadDiscardsResultAfterSwitchingTrackOrAccount() async {
        for switchTrack in [true, false] {
            let dir = tempDirectory()
            let provider = FakeLyricsProvider()
            var account = "fixture-account-a"
            let store = makeStore(provider, dir: dir, accountID: { account })
            let oldTrack = makeTrack("sc:13", "Fixture")
            let nextTrack = makeTrack("sc:14", "Fixture")
            let old = sample(["Кэш старого трека"])
            let next = sample(["Кэш нового трека"])
            provider.byTitle[oldTrack.title] = old
            await store.load(for: oldTrack)

            let gate = LyricsReloadGate()
            let fresh = sample(["Опоздавший результат"])
            provider.onFind = { query in
                if query.key == nextTrack.ref { return next }
                return await gate.waitForResult(fresh)
            }
            let pending = Task { await store.reload(for: oldTrack) }
            for _ in 0..<1_000 {
                if await gate.started { break }
                try? await Task.sleep(for: .milliseconds(2))
            }
            let started = await gate.started
            XCTAssertTrue(started, "ручной поиск ждёт ответа")
            if switchTrack {
                await store.load(for: nextTrack)
                XCTAssertEqual(store.trackRef, nextTrack.ref)
            } else {
                account = "fixture-account-b"
            }
            await gate.release()
            await pending.value

            XCTAssertEqual(store.lyrics, switchTrack ? next : old)
            let disk = LyricsCache(directory: dir.appendingPathComponent("cache"))
            XCTAssertEqual(disk.snapshot(oldTrack.ref), old)
        }
    }

    /// Скачали трек без текста — текст, найденный позже, тоже ложится рядом с ним.
    func testPinnedWithoutLyricsPicksUpLaterFind() async {
        let dir = tempDirectory()
        let provider = FakeLyricsProvider()
        let track = makeTrack("ym:8", "A")
        await makeStore(provider, dir: dir).pin(track)
        try? FileManager.default.removeItem(at: dir.appendingPathComponent("cache"))

        provider.byTitle["Song ym:8"] = sample()
        let online = makeStore(provider, dir: dir)
        await online.load(for: track)
        XCTAssertNotNil(online.lyrics)
        try? FileManager.default.removeItem(at: dir.appendingPathComponent("cache"))

        OfflineFlag.set(true)
        defer { OfflineFlag.set(false) }
        provider.failFind = true
        let offline = makeStore(provider, dir: dir)
        await offline.load(for: track)
        XCTAssertEqual(offline.lyrics?.lines.map(\.text), ["Раз", "", "Два"])
    }

    func testNotFoundIsCachedButErrorsAreNot() async {
        let dir = tempDirectory()
        let provider = FakeLyricsProvider()
        let track = makeTrack("ym:5", "B")
        let store = makeStore(provider, dir: dir)
        await store.load(for: track)
        XCTAssertNil(store.lyrics)
        XCTAssertEqual(store.failed, "Текст не найден")
        let again = makeStore(provider, dir: dir)
        await again.load(for: track)
        XCTAssertEqual(again.failed, "Текст не найден")
        XCTAssertEqual(provider.calls("find"), 1, "«не найдено» свежее — в сеть не идём")

        let other = makeTrack("ym:6", "B")
        provider.failFind = true
        await again.load(for: other)
        XCTAssertEqual(again.failed, "Текст не найден")
        provider.failFind = false
        provider.byTitle["Song ym:6"] = sample()
        let third = makeStore(provider, dir: dir)
        await third.load(for: other)
        XCTAssertNotNil(third.lyrics, "сбой сети не кэшируется")
    }

    func testCacheRecheckAndPrune() {
        let dir = tempDirectory()
        let cache = LyricsCache(directory: dir)
        let now = Date()
        cache.put("sc:none", nil, now: now.addingTimeInterval(-31 * 60))
        XCTAssertTrue(cache.lookup("sc:none", now: now) == nil, "устаревшее «нет» — снова в сеть")
        cache.put("sc:fresh-none", nil, now: now)
        guard case .some(.none) = cache.lookup("sc:fresh-none", now: now) else { return XCTFail("свежее «нет» — из кэша") }

        let day: TimeInterval = 86_400
        cache.put("sc:old", sample(), now: now.addingTimeInterval(-8 * day))
        cache.put("sc:liked", sample(), now: now.addingTimeInterval(-8 * day))
        cache.put("sc:ancient", sample(), now: now.addingTimeInterval(-15 * day))
        cache.put("sc:fresh", sample(), now: now)
        let removed = cache.prune(now: now, isLiked: { $0 == "sc:liked" || $0 == "sc:ancient" })
        XCTAssertEqual(removed, 2)
        XCTAssertNil(cache.get("sc:old"))
        XCTAssertNil(cache.get("sc:ancient"))
        XCTAssertNotNil(cache.get("sc:liked"))
        XCTAssertNotNil(cache.get("sc:fresh"))
    }

    func testCacheSanitizesOldTimecodes() {
        let cache = LyricsCache(directory: tempDirectory())
        let dirty = Lyrics(lines: [LyricLine(id: 0, start: 1, end: 2, text: "Я,[00:22.064] [00:00.000]а", words: [])],
                           synced: true, source: Lyrics.lrclib)
        cache.put("sc:dirty", dirty)
        XCTAssertEqual(cache.get("sc:dirty")?.lyrics?.lines.first?.text, "Я, а")
    }

    func testCacheFromOlderParserIsSearchedAgain() throws {
        let cache = LyricsCache(directory: tempDirectory())
        let lyrics = Lyrics(lines: [LyricLine(id: 0, start: 1, end: 2, text: "They're not like you", words: [])],
                            synced: true, source: Lyrics.lrclib)
        cache.put("sc:old", lyrics)
        XCTAssertFalse(cache.lookup("sc:old") == nil, "запись текущего разбора — из кэша")
        // файл без версии — как записала сборка до версий разбора
        let url = cache.file(for: "sc:old")
        var json = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
        json["v"] = nil
        try JSONSerialization.data(withJSONObject: json).write(to: url)
        XCTAssertTrue(cache.lookup("sc:old") == nil, "старый разбор — искать заново")
        XCTAssertNotNil(cache.get("sc:old"), "а без сети годится и он")
    }

    func testShowingExtendsCacheLife() {
        let dir = tempDirectory()
        let cache = LyricsCache(directory: dir)
        let now = Date()
        cache.put("sc:1", sample(), now: now.addingTimeInterval(-6 * 86_400))
        _ = cache.lookup("sc:1", now: now) // показ продлевает срок
        XCTAssertEqual(cache.prune(now: now.addingTimeInterval(3 * 86_400), isLiked: { _ in false }), 0)
        XCTAssertEqual(cache.file(for: "sc:1").lastPathComponent, "sc%3A1.json")
    }

    func testOffsetsPersist() {
        let dir = tempDirectory()
        let provider = FakeLyricsProvider()
        let store = makeStore(provider, dir: dir)
        XCTAssertEqual(store.offset(for: "sc:1"), 0)
        store.setOffset(0.25, for: "sc:1")
        store.setOffset(99, for: "sc:2")
        XCTAssertEqual(store.offset(for: "sc:1"), 0.25)
        XCTAssertEqual(store.offset(for: "sc:2"), 15)
        let again = makeStore(provider, dir: dir)
        XCTAssertEqual(again.offset(for: "sc:1"), 0.25)
        again.setOffset(0, for: "sc:1")
        XCTAssertNil(again.offsets["sc:1"], "0 — запись удаляется")
    }

    func testTranslationAndNotes() async throws {
        let dir = tempDirectory()
        let provider = FakeLyricsProvider()
        provider.byTitle["Song sc:1"] = sample(["One", "", "Two"])
        provider.translation = (["Один", "", "Два"], "en")
        provider.annotations = [LyricsAnnotation(lines: ["Two"], body: "про два", reviewed: true)]
        let store = makeStore(provider, dir: dir)
        await store.load(for: makeTrack("sc:1", "A"))
        await store.translate(to: "ru")
        XCTAssertEqual(store.translation, [0: "Один", 2: "Два"])
        XCTAssertEqual(store.translationLanguage, "ru")
        XCTAssertFalse(store.translating)

        // аннотации грузятся в фоне
        for _ in 0 ..< 50 where store.notes.isEmpty { try await Task.sleep(nanoseconds: 10_000_000) }
        XCTAssertEqual(store.notes[2]?.body, "про два")

        // следующий трек переводится сам, язык тот же — «уже на этом языке» без сообщения
        provider.byTitle["Song sc:2"] = sample(["Раз"])
        provider.translation = (["Раз"], "ru")
        await store.load(for: makeTrack("sc:2", "A"))
        XCTAssertEqual(store.translation, [:])
        XCTAssertNil(store.translationMessage)
        await store.translate(to: "ru")
        XCTAssertEqual(store.translationMessage, "Текст уже на этом языке")

        store.clearTranslation()
        XCTAssertNil(store.translationLanguage)
        provider.translation = nil
        await store.translate(to: "en")
        XCTAssertEqual(store.translationMessage, "Перевод не удался, попробуй позже")
        XCTAssertNotNil(store.lyrics, "ошибка перевода текст не прячет")
    }

    func testViewSettings() {
        let store = makeStore(FakeLyricsProvider(), dir: tempDirectory())
        XCTAssertEqual(store.mode, .words)
        XCTAssertEqual(store.size, .l)
        XCTAssertEqual(store.style, .blur)
        XCTAssertEqual(store.animation, .normal)
        store.animation = .ladder
        store.size = .xl
        XCTAssertEqual(store.animation, .ladder)
        XCTAssertEqual(store.size, .xl)
    }
}
