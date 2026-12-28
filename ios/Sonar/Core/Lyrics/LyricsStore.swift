import Foundation
import Observation

/// Текст текущего трека (порт `windows/src/lyrics/lyrics.svelte.ts`): память на ~100 треков → кэш на
/// телефоне (`LyricsCache`) → поиск (`ServerFirstLyrics`: свой текст Sonar → lrclib → NetEase → Genius), предзагрузка следующего,
/// сдвиг синхронизации на трек, аннотации Genius, перевод и настройки вида `lyrics.*`.
@MainActor
@Observable
final class LyricsStore {
    static let shared = LyricsStore(accountID: { AccountStore.shared.user?.id },
                                    isCurrent: { PlaybackEngine.shared.current?.ref == $0 })

    /// Текст для `trackRef`. nil — грузится или не найден (`loading` / `failed`).
    private(set) var lyrics: Lyrics?
    private(set) var original: Lyrics? {
        didSet {
            guard let original, let trackRef else { lyrics = nil; return }
            lyrics = adjusted(original, ref: trackRef)
        }
    }
    private var drift: [String: LyricsDrift] = [:]
    private var driftFile: URL { offsetsFile.appendingPathExtension("marks") }

    private func adjusted(_ source: Lyrics, ref: String) -> Lyrics {
        guard !drift.isEmpty else { return source }
        let key = LyricsDrift.key(owner: accountID(), ref: ref, source: source)
        return drift[key]?.apply(to: source) ?? source
    }

    func calibrate(_ marks: LyricsDrift?, for ref: String, expected: Lyrics) -> Bool {
        guard ref == trackRef, isCurrent(ref), expected == original else { return false }
        let key = LyricsDrift.key(owner: accountID(), ref: ref, source: expected)
        var saved = drift
        saved[key] = marks
        let result: Lyrics
        if let marks {
            guard let corrected = marks.apply(to: expected) else { return false }
            result = corrected
        } else {
            result = expected
        }
        do {
            try FileManager.default.createDirectory(at: driftFile.deletingLastPathComponent(), withIntermediateDirectories: true)
            try JSONEncoder().encode(saved).write(to: driftFile, options: .atomic)
        } catch { return false }
        drift = saved
        lyrics = result
        setOffset(0, for: ref)
        return true
    }
    private(set) var trackRef: String?
    private(set) var loading = false
    /// «Текст не найден» — показать пустое состояние (без тостов, LYRICS.md §7).
    private(set) var failed: String?

    /// id строки → перевод. Пусто — перевода нет (паузы и строки без перевода — без ключа).
    private(set) var translation: [Int: String] = [:]
    /// Перевод идёт.
    private(set) var translating = false
    /// На какой язык переводим (`ru`, `en`, `uk`). Не nil — следующие треки переводятся сами, пока не
    /// `clearTranslation()` (как «Перевести» в Windows держится между треками).
    private(set) var translationLanguage: String?
    /// Сообщение о переводе для тоста: «Текст уже на этом языке», «Перевод не удался, попробуй позже».
    var translationMessage: String?
    /// id строки → транслитерация (только с сервера Sonar, PACK_2 §3: CJK, хангыль, арабский, кириллица не для ru/uk).
    private(set) var transliteration: [Int: String] = [:]
    /// Показывать транслитерацию под строкой (меню текста → «Транслитерация»).
    var translitOn = false
    /// Транслитерация, которую сейчас рисует экран текста.
    var shownTransliteration: [Int: String] { translitOn ? transliteration : [:] }

    /// Аннотации Genius: id строки → пояснение. Грузятся в фоне после текста; нет на Genius — пусто.
    private(set) var notes: [Int: LyricsAnnotation] = [:]

    /// Сдвиги синхронизации, ref → мс (как `track_prefs.lyrics_offset_ms`; 0 — записи нет).
    private(set) var offsets: [String: Int] = [:]

    static let notFound = "Текст не найден"
    static let memoryMax = 100

    /// Только локальные оригиналы для волны; не запускаем поиск и не трогаем срок хранения.
    func waveOriginals(_ refs: Set<String>) async -> [String: [String]] {
        let local = Dictionary(uniqueKeysWithValues: refs.compactMap { ref in (memory[ref] ?? nil).map { (ref, $0) } })
        let cache = self.cache
        let pinned = self.pinned
        return await Task.detached(priority: .utility) {
            var out: [String: [String]] = [:]
            for ref in refs {
                guard let lyrics = local[ref] ?? cache.snapshot(ref) ?? pinned.snapshot(ref) else { continue }
                var seen = Set<String>()
                out[ref] = lyrics.lines.lazy.filter { line in
                    !line.isBackground && !line.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                        && (!lyrics.synced || seen.insert("\((line.start * 1000).rounded()):\(line.text)").inserted)
                }.prefix(300).map { String($0.text.prefix(500)) }
            }
            return out
        }.value
    }

    @ObservationIgnored private let provider: LyricsProviding
    @ObservationIgnored private let cache: LyricsCache
    /// Тексты скачанных треков (`DownloadStore.onSaved`): не чистятся и в офлайне показываются без срока.
    @ObservationIgnored private let pinned: LyricsCache
    @ObservationIgnored private let offsetsFile: URL
    @ObservationIgnored private let settings: SettingsStore
    /// ref → текст (nil — «не найдено»), новые в конце.
    @ObservationIgnored private var memory: [String: Lyrics?] = [:]
    /// Два снимка для пары. Запрос B при подготовке не сбрасывает ревизию уже выбранной A.
    @ObservationIgnored private var vocalSnapshots: [(ref: String, lyrics: Lyrics, offset: Double, durationMs: Double,
                                                      result: BlendVocalSnapshot?)] = []
    @ObservationIgnored private var vocalRevision = 0
    @ObservationIgnored private var memoryOrder: [String] = []
    @ObservationIgnored private var inflight: [String: Task<Lyrics?, Error>] = [:]
    /// ref → когда сверяли текст из кэша со своим текстом на сервере (раз в `LyricsServer.recheck`).
    @ObservationIgnored private var ownChecked: [String: Date] = [:]
    @ObservationIgnored private var notesCache: [String: [LyricsAnnotation]] = [:]
    @ObservationIgnored private var translationCache: [String: [Int: String]] = [:]
    @ObservationIgnored private var translitCache: [String: [Int: String]] = [:]
    @ObservationIgnored private let translateFiles = LyricsTranslateCache()
    /// Сервер ответил «перевод выключен» (нет ключа Groq) — до перезапуска переводит прежний путь.
    @ObservationIgnored private var serverTranslateOff = false
    /// Растёт при каждой смене трека — устаревшие ответы не применяются.
    @ObservationIgnored private var generation = 0
    @ObservationIgnored private var refreshToken: Int?
    @ObservationIgnored private let accountID: @MainActor () -> String?
    @ObservationIgnored private let isCurrent: @MainActor (String) -> Bool

    /// `isLiked` — трек в Любимых (кэш у них живёт две недели). Без аргументов — общие хранилища приложения.
    init(provider: LyricsProviding = ServerFirstLyrics(), cache: LyricsCache = LyricsCache(), pinned: LyricsCache? = nil,
         offsetsFile: URL? = nil, settings: SettingsStore? = nil, isLiked: ((String) -> Bool)? = nil,
         accountID: @escaping @MainActor () -> String? = { nil },
         isCurrent: @escaping @MainActor (String) -> Bool = { _ in true }) {
        self.provider = provider
        self.cache = cache
        self.accountID = accountID
        self.isCurrent = isCurrent
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        self.pinned = pinned ?? LyricsCache(directory: base.appendingPathComponent("Sonar/Downloads/lyrics", isDirectory: true))
        self.offsetsFile = offsetsFile ?? base.appendingPathComponent("Sonar/lyrics-offsets.json")
        self.settings = settings ?? .shared
        if let data = try? Data(contentsOf: self.offsetsFile), let saved = try? JSONDecoder().decode([String: Int].self, from: data) {
            offsets = saved
        }
        if let bytes = try? Data(contentsOf: driftFile),
           let saved = try? JSONDecoder().decode([String: LyricsDrift].self, from: bytes) { drift = saved }
        let liked = isLiked ?? { LibraryStore.shared.likedRefs.contains($0) }
        // в офлайне кэш не чистим: новый текст без сети не найти
        if !OfflineFlag.isOn { cache.prune(isLiked: liked) }
    }

    // MARK: текст

    private(set) var manual: Lrclib.Edition?
    private var loadedEdition: URL?
    private let editionStorage = LyricEditionStorage()

    func editionFile(_ ref: String) -> URL {
        let owner = accountID().map { "u:" + $0 } ?? "guest"
        let key = "\(owner.utf8.count):\(owner):\(ref)"
        return LyricsCache(directory: offsetsFile.appendingPathExtension("versions")).file(for: key)
    }

    func choose(_ choice: Lrclib.Edition?, for track: Track, file: URL) async -> Bool {
        guard trackRef == track.ref, isCurrent(track.ref), loadedEdition == file, file == editionFile(track.ref) else { return false }
        let token = generation
        guard await editionStorage.save(choice, to: file), token == generation,
              isCurrent(track.ref), file == editionFile(track.ref) else { return false }
        await show(track)
        return true
    }

    /// Текст трека: память → кэш → скачанное → сеть. Повторный вызов для того же трека — из памяти, без запроса.
    func load(for track: Track) async {
        if track.ref == trackRef, loadedEdition == editionFile(track.ref), lyrics != nil || loading || failed != nil { return }
        await show(track)
    }

    /// «Найти заново»: ищем мимо кэшей, но меняем старый текст только после успешного поиска.
    func reload(for track: Track) async {
        let ref = track.ref
        guard manual == nil, trackRef == ref, isCurrent(ref), refreshToken != generation else { return }
        let downloaded = Self.nonempty(pinned.snapshot(ref))
        let previous = Self.nonempty(original) ?? Self.nonempty(memory[ref] ?? nil)
            ?? Self.nonempty(cache.snapshot(ref)) ?? downloaded
        if let previous {
            original = previous
            failed = nil
        }
        guard !OfflineFlag.isOn else { return }

        generation += 1
        let token = generation
        let account = accountID()
        refreshToken = token
        loading = previous == nil
        translating = false
        defer {
            if refreshToken == token { refreshToken = nil }
            if generation == token { loading = false }
        }

        inflight.removeValue(forKey: ref)?.cancel()
        await provider.recheck(ref)
        guard generation == token, trackRef == ref, isCurrent(ref), account == accountID(),
              !OfflineFlag.isOn, !Task.isCancelled else { return }
        let result = try? await provider.find(LyricsQuery(track))
        guard generation == token, trackRef == ref, isCurrent(ref), account == accountID(),
              !OfflineFlag.isOn, !Task.isCancelled else { return }

        guard let fresh = Self.nonempty(result),
              Self.canRefresh(previous, with: fresh), Self.canRefresh(downloaded, with: fresh) else {
            if previous == nil { failed = Self.notFound }
            return
        }
        cache.put(ref, fresh)
        if FileManager.default.fileExists(atPath: pinned.file(for: ref).path) { pinned.put(ref, fresh) }
        remember(ref, fresh)
        guard fresh != previous else { return }
        notesCache[ref] = nil
        translationCache = translationCache.filter { !$0.key.hasPrefix("\(ref)|") }
        translitCache = translitCache.filter { !$0.key.hasPrefix("\(ref)|") }
        notes = [:]
        translation = [:]
        transliteration = [:]
        failed = nil
        original = fresh
        loading = false
        Task { await loadNotes(track, fresh, token: token) }
        if let language = translationLanguage {
            Task {
                guard token == generation, translationLanguage == language else { return }
                await translate(to: language, quiet: true)
            }
        }
    }

    private static func nonempty(_ lyrics: Lyrics?) -> Lyrics? {
        guard let lyrics, lyrics.lines.contains(where: {
            !$0.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        }) else { return nil }
        return lyrics
    }

    private static func canRefresh(_ old: Lyrics?, with fresh: Lyrics) -> Bool {
        guard let old else { return true }
        guard !old.synced || fresh.synced, !old.wordSynced || fresh.wordSynced else { return false }
        // Собственный текст меняется только новым текстом Sonar. Неизвестный источник не подменяем.
        if old.source == LyricsServer.source { return fresh.source == LyricsServer.source }
        return [Lyrics.lrclib, Lyrics.netease, Lyrics.genius].contains(old.source)
    }

    /// Подгрузить текст заранее (следующий трек очереди) — в память и кэш, на экран не выводится.
    func preload(_ track: Track) async {
        guard memory[track.ref] == nil else { return }
        _ = try? await fetch(track)
    }

    /// Экран текста закрыт и трека нет — забыть текущий.
    func reset() {
        generation += 1
        trackRef = nil
        manual = nil
        loadedEdition = nil
        original = nil
        loading = false
        failed = nil
        notes = [:]
        translation = [:]
        transliteration = [:]
    }

    private func show(_ track: Track) async {
        generation += 1
        let token = generation
        let ref = track.ref
        trackRef = ref
        original = nil
        failed = nil
        notes = [:]
        transliteration = [:]
        translation = [:]
        loading = true
        translating = false
        let file = editionFile(ref)
        loadedEdition = file
        manual = nil
        let saved = await editionStorage.read(file)
        guard token == generation, file == editionFile(ref) else { return }
        manual = saved
        let found: Lyrics?
        do {
            if let saved { found = saved.lyrics }
            else { found = try await fetch(track) }
        } catch {
            // сеть не ответила — тихо «Текст не найден» (не кэшируется, в следующий раз — снова в сеть)
            guard token == generation else { return }
            loading = false
            failed = Self.notFound
            return
        }
        guard token == generation else { return }
        loading = false
        guard let found, !found.lines.isEmpty else {
            failed = Self.notFound
            return
        }
        original = found
        // пояснения Genius и перевод — только с сетью
        guard !OfflineFlag.isOn else { return }
        Task { await loadNotes(track, found, token: token) }
        if let language = translationLanguage { await translate(to: language, quiet: true) }
    }

    /// Память → кэш → скачанное → сеть (одновременные запросы одного трека — один поиск).
    private func fetch(_ track: Track) async throws -> Lyrics? {
        let ref = track.ref
        // Предзагрузка/скачивание не запускают второй поиск, пока пользователь уже ищет этот текст.
        if trackRef == ref, refreshToken == generation { return original }
        if let hit = memory[ref] {
            touch(ref)
            if let hit { recheckOwn(track, cached: hit) }
            return hit
        }
        if let hit = cache.lookup(ref) {
            remember(ref, hit)
            if let hit { recheckOwn(track, cached: hit) }
            return hit
        }
        // скачанный трек: текст рядом; без сети годится и «не найдено» любой давности
        let offline = OfflineFlag.isOn
        if let entry = pinned.get(ref), entry.lyrics != nil || offline {
            remember(ref, entry.lyrics)
            return entry.lyrics
        }
        if offline, let entry = cache.get(ref) {
            remember(ref, entry.lyrics)
            return entry.lyrics
        }
        if let running = inflight[ref] { return try await running.value }
        let provider = provider
        let query = LyricsQuery(track)
        let task = Task { try await provider.find(query) }
        inflight[ref] = task
        defer { if inflight[ref] == task { inflight[ref] = nil } }
        let found = try await task.value
        // Отменённый или заменённый запрос не должен записать результат поверх ручного поиска.
        guard inflight[ref] == task else { throw CancellationError() }
        let saved = Self.nonempty(found)
        if saved == nil, let previous = Self.nonempty(cache.snapshot(ref)) {
            remember(ref, previous)
            return previous
        }
        cache.put(ref, saved)
        if FileManager.default.fileExists(atPath: pinned.file(for: ref).path) { pinned.put(ref, saved) }
        remember(ref, saved)
        return saved
    }

    /// Свой текст могли добавить, поменять или снять в админке (PACK_1 §5): кэш показываем сразу, сверяем фоном.
    private func recheckOwn(_ track: Track, cached: Lyrics) {
        let ref = track.ref
        guard !OfflineFlag.isOn, refreshToken != generation,
              LyricsServer.recheckDue(last: ownChecked[ref], now: Date()) else { return }
        ownChecked[ref] = Date()
        let provider = provider
        let query = LyricsQuery(track)
        let token = generation
        let account = accountID()
        Task {
            // Фоновый промах, в том числе пустой fallback после ответа сервера, не удаляет текст.
            guard let fresh = Self.nonempty(await provider.recheckOwn(query, cached: cached)),
                  generation == token, !OfflineFlag.isOn, account == accountID(),
                  (memory[ref] ?? nil) == cached, Self.canRefresh(cached, with: fresh) else { return }
            cache.put(ref, fresh)
            remember(ref, fresh)
            if trackRef == ref, manual == nil, isCurrent(ref) { original = fresh }
        }
    }

    /// Трек скачан — текст рядом с ним. Текста нет — пустая запись: найдётся позже — `fetch` её обновит.
    /// Сеть упала — ничего не пишем.
    func pin(_ track: Track) async {
        let found: Lyrics?
        do { found = try await fetch(track) } catch { return }
        pinned.put(track.ref, found)
    }

    /// Скачанный трек удалён.
    func unpin(_ ref: String) {
        pinned.remove(ref)
    }

    private func remember(_ ref: String, _ lyrics: Lyrics?) {
        memory[ref] = .some(lyrics)
        touch(ref)
        while memoryOrder.count > Self.memoryMax {
            memory[memoryOrder.removeFirst()] = nil
        }
    }

    private func touch(_ ref: String) {
        memoryOrder.removeAll { $0 == ref }
        memoryOrder.append(ref)
    }

    // MARK: аннотации Genius

    private func loadNotes(_ track: Track, _ lyrics: Lyrics, token: Int) async {
        var annotations = notesCache[track.ref]
        if annotations == nil {
            guard let fetched = try? await provider.annotations(LyricsQuery(track)) else { return }
            notesCache[track.ref] = fetched
            if notesCache.count > 30, let any = notesCache.keys.first(where: { $0 != track.ref }) { notesCache[any] = nil }
            annotations = fetched
        }
        guard token == generation, let annotations else { return }
        let byIndex = LyricsAnnotations.map(lyrics.lines.map(\.text), annotations)
        notes = Dictionary(uniqueKeysWithValues: byIndex.compactMap { index, note in
            lyrics.lines.indices.contains(index) ? (lyrics.lines[index].id, note) : nil
        })
    }

    // MARK: вокал для сведения (docs/BLEND.md, «После вокала»)

    /// Сборщику сета нужна копия уже загруженных строк, без вытеснения двух снимков активной пары.
    func loadedVocals(_ ref: String) -> (lyrics: Lyrics, offset: Double)? {
        let loaded = trackRef == ref ? lyrics : (memory[ref] ?? nil).map { adjusted($0, ref: ref) }
        guard let loaded, loaded.synced else { return nil }
        return (loaded, offset(for: ref))
    }

    /// Где поют в треке `ref` — по уже загруженному синхронному тексту (сеть не трогает: нет текста — нет
    /// подсказки, сведение работает по звуку). Тот же текст, сдвиг и длина — тот же снимок и та же версия.
    func blendVocals(_ ref: String, durationMs: Double) -> BlendVocalSnapshot? {
        guard let (loaded, offset) = loadedVocals(ref) else { return nil }
        if let index = vocalSnapshots.firstIndex(where: {
            $0.ref == ref && $0.offset == offset && $0.durationMs == durationMs && $0.lyrics == loaded
        }) {
            if index != 0 { vocalSnapshots.swapAt(0, index) }
            return vocalSnapshots[0].result
        }
        let result = BlendVocalCues.timing(loaded, offsetSec: offset, durationMs: durationMs).map { timing in
            vocalRevision += 1
            return BlendVocalSnapshot(revision: vocalRevision, timing: timing)
        }
        if vocalSnapshots.count == 2 { vocalSnapshots.removeLast() }
        vocalSnapshots.insert((ref, loaded, offset, durationMs, result), at: 0)
        return result
    }

    // MARK: сдвиг синхронизации (LYRICS.md §5)

    /// Сдвиг текста трека, секунды (−15…+15). Прибавляется к позиции до поиска строки и слова.
    func offset(for ref: String) -> Double {
        LyricsClock.offsetFromMs(offsets[ref])
    }

    /// 0 — запись удаляется.
    func setOffset(_ seconds: Double, for ref: String) {
        let ms = LyricsClock.offsetToMs(seconds)
        if ms == 0 { offsets[ref] = nil } else { offsets[ref] = ms }
        try? FileManager.default.createDirectory(at: offsetsFile.deletingLastPathComponent(), withIntermediateDirectories: true)
        if let data = try? JSONEncoder().encode(offsets) { try? data.write(to: offsetsFile, options: .atomic) }
    }

    // MARK: перевод (translate.rs)

    /// Перевести текущий текст на `language` (`ru` / `en` / `uk` — язык интерфейса). Следующие треки
    /// переводятся сами, пока не `clearTranslation()`. Не вышло — `translationMessage`.
    func translate(to language: String) async {
        translationLanguage = language
        await translate(to: language, quiet: false)
    }

    /// `quiet` — для следующего трека: без сообщения «уже на этом языке».
    private func translate(to language: String, quiet: Bool) async {
        guard let ref = trackRef, let lyrics, !lyrics.lines.isEmpty else { return }
        let key = LyricsDrift.key(owner: accountID(), ref: ref, source: lyrics) + "|" + language
        if let hit = translationCache[key] {
            translation = hit
            transliteration = translitCache[key] ?? [:]
            return
        }
        let token = generation
        translating = true
        defer { if token == generation { translating = false } }
        // сначала сервер Sonar (перевод + транслитерация), не вышло — прежний путь
        if manual == nil, let own = await fromServer(ref: ref, language: language, lines: lyrics.lines) {
            guard token == generation, translationLanguage == language else { return }
            if own.same {
                translation = [:]
                transliteration = [:]
                if !quiet { translationMessage = "Текст уже на этом языке" }
                return
            }
            translationCache[key] = own.tr
            translitCache[key] = own.translit
            translation = own.tr
            transliteration = own.translit
            return
        }
        do {
            let result = try await provider.translate(lyrics.lines.map(\.text), to: language)
            guard token == generation, translationLanguage == language else { return }
            // текст уже на этом языке — переводить нечего
            if result.source == language {
                translation = [:]
                if !quiet { translationMessage = "Текст уже на этом языке" }
                return
            }
            var map: [Int: String] = [:]
            for (index, line) in lyrics.lines.enumerated() where index < result.lines.count {
                let text = result.lines[index]
                if !line.text.isEmpty, !text.isEmpty { map[line.id] = text }
            }
            translationCache[key] = map
            if translationCache.count > 30, let any = translationCache.keys.first(where: { $0 != key }) { translationCache[any] = nil }
            translation = map
        } catch {
            if token == generation, !quiet { translationMessage = "Перевод не удался, попробуй позже" }
        }
    }

    /// Перевод с сервера: из файла на телефоне или запросом (вход обязателен). nil — сервер недоступен.
    private func fromServer(ref: String, language: String, lines: [LyricLine]) async
        -> (same: Bool, tr: [Int: String], translit: [Int: String])? {
        let (sent, at) = LyricsTranslate.compact(lines.map(\.text))
        guard !sent.isEmpty, !serverTranslateOff else { return nil }
        var result = translateFiles.load(ref, language, lines: sent)
        if result == nil, let creds = LyricsServer.credentials() {
            do {
                let r = try await LyricsTranslate.request(base: creds.base, token: creds.token, ref: ref, lang: language, lines: sent)
                translateFiles.save(r, ref, language, lines: sent)
                result = r
            } catch {
                if (error as? ServiceError)?.message == "translate_off" { serverTranslateOff = true }
            }
        }
        guard let result else { return nil }
        if result.same { return (true, [:], [:]) }
        guard let spread = LyricsTranslate.expand(result, at: at, total: lines.count) else { return nil }
        var tr: [Int: String] = [:]
        var tl: [Int: String] = [:]
        for (i, line) in lines.enumerated() {
            if !spread.tr[i].isEmpty { tr[line.id] = spread.tr[i] }
            if let t = spread.translit[i] { tl[line.id] = t }
        }
        return (false, tr, tl)
    }

    /// Выключить перевод (и для следующих треков).
    func clearTranslation() {
        translationLanguage = nil
        translation = [:]
        transliteration = [:]
        translationMessage = nil
    }

    // MARK: настройки вида (SETTINGS.md «Текст песни»)

    static let modeKey = "lyrics.mode"
    static let sizeKey = "lyrics.size"
    static let styleKey = "lyrics.style"
    static let animationKey = "lyrics.animation"

    /// «По словам» / «По строкам».
    var mode: LyricsMode {
        get { LyricsMode(rawValue: settings.string(Self.modeKey)) ?? .words }
        set { settings.set(Self.modeKey, .string(newValue.rawValue)) }
    }

    var size: LyricsSize {
        get { LyricsSize(rawValue: settings.string(Self.sizeKey)) ?? .l }
        set { settings.set(Self.sizeKey, .string(newValue.rawValue)) }
    }

    var style: LyricsTextStyle {
        get { LyricsTextStyle(rawValue: settings.string(Self.styleKey)) ?? .blur }
        set { settings.set(Self.styleKey, .string(newValue.rawValue)) }
    }

    var animation: LyricsAnimation {
        get { LyricsAnimation(rawValue: settings.string(Self.animationKey)) ?? .normal }
        set { settings.set(Self.animationKey, .string(newValue.rawValue)) }
    }

    /// Караоке по словам для текущего текста: режим «По словам» и время строк есть (слов нет — делятся по длине, как в Windows).
    var wordsOn: Bool { mode == .words && lyrics?.synced == true }
}

/// Последовательная запись и загрузка версий вне потока интерфейса.
private actor LyricEditionStorage {
    func read(_ file: URL) -> Lrclib.Edition? {
        guard let data = try? Data(contentsOf: file), data.count <= 4 * 1024 * 1024,
              let choice = try? JSONDecoder().decode(Lrclib.Edition.self, from: data),
              !choice.lyrics.lines.isEmpty else { return nil }
        return choice
    }

    func save(_ choice: Lrclib.Edition?, to file: URL) -> Bool {
        do {
            if let choice {
                let data = try JSONEncoder().encode(choice)
                guard data.count <= 4 * 1024 * 1024 else { return false }
                try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
                try data.write(to: file, options: .atomic)
            } else if FileManager.default.fileExists(atPath: file.path) {
                try FileManager.default.removeItem(at: file)
            }
        } catch { return false }
        return true
    }
}
