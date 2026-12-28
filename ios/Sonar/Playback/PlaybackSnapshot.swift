import CryptoKit
import Foundation

// Локальный снимок очереди для восстановления после аварии (docs/RELIABILITY_7.md п.7): модель, строгий разбор и выбор
// снимка — чистая логика без плеера; файлы — `PlaybackSnapshotStore.swift`, запись — `SnapshotWriter.swift`.
// Менять во всех местах: Windows (`windows/src/player/snapshot.ts`, `store/snapshot.rs`), iOS (этот файл), Android.

/// Откуда очередь: обычный список, подборка «Для тебя» или Sonar Mix / «Волна по треку».
/// Волну продолжить нельзя без новой сессии (`MyWave.start` — запрос в сеть, пул и вкусы сессии не хранятся),
/// поэтому «волна» поднимается обычной очередью с тем же названием; источник нужен, чтобы подпись и подборка не терялись.
enum SnapshotSource: String, Codable, Sendable {
    case queue, mix, wave
}

/// Источник задаётся при запуске списка, а не выводится из названия очереди или альбома трека.
/// Для плейлиста настоящие ID уже хранятся в PlaylistQueue. Альбом хранит исходный номер строки.
enum PlaybackOrigin: Codable, Equatable, Sendable {
    case playlist
    case album(ref: String, total: Int, rows: [Int: Int])

    static func album(_ ref: String?, count: Int) -> Self? {
        guard let ref, validAlbum(ref), count > 0 else { return nil }
        return .album(ref: ref, total: count, rows: Dictionary(uniqueKeysWithValues: (0..<count).map { ($0, $0) }))
    }

    private static func validAlbum(_ ref: String) -> Bool {
        ref.utf8.count <= 512 && ref.wholeMatch(of: #/[a-z]+alb:[a-zA-Z0-9_-][a-zA-Z0-9_.:-]*/#) != nil
    }

    func validated(count: Int) -> Self? {
        guard case let .album(ref, total, rows) = self else { return self }
        guard Self.validAlbum(ref), !rows.isEmpty, rows.count <= count,
              Set(rows.values).count == rows.count, total > 0,
              rows.allSatisfy({ (0..<count).contains($0.key) && (0..<total).contains($0.value) }) else { return nil }
        return self
    }

    func remapped(_ indices: [Int: Int]) -> Self? {
        guard case let .album(ref, total, original) = self else { return self }
        var mapped: [Int: Int] = [:]
        for (old, new) in indices { mapped[new] = original[old] }
        return mapped.isEmpty ? nil : .album(ref: ref, total: total, rows: mapped)
    }

    func albumRow(_ index: Int) -> (number: Int, total: Int)? {
        guard case let .album(_, total, rows) = self, let row = rows[index], row >= 0, row < total else { return nil }
        return (row + 1, total)
    }

    static func canResume(_ track: Track, position: Double, duration: Double, hidden: Bool,
                          unavailable: Bool, automatic: Bool) -> Bool {
        !hidden && !unavailable && !automatic && track.available && !track.ref.isEmpty &&
            position.isFinite && position > 0 && duration.isFinite && (duration == 0 || position < duration)
    }
}

/// Поколения очереди и конкретного вхождения хранятся только в памяти,
/// чтобы возврат из комнаты или итогов не сделал приватное прослушивание публичным.
struct PlaybackPrivacy: Equatable, Sendable {
    let queue: UInt64?
    var selection: UInt64?

    init(_ mark: UInt64?) {
        queue = mark
        selection = mark
    }

    func permits(_ mark: UInt64?) -> Bool {
        mark != nil && selection == mark
    }
}

/// Отметка принадлежит индексу, даже если ref встречается ещё раз.
/// Во время удаления индекс нужен для отмены. На диск идут только живые строки.
struct QueueMarks: Codable, Equatable, Sendable {
    var manual: Set<Int> = []
    var pinned: Set<Int> = []

    func kept(in order: [Int]) -> Self {
        guard !manual.isEmpty || !pinned.isEmpty else { return self }
        let live = Set(order)
        return Self(manual: manual.intersection(live), pinned: pinned.intersection(live))
    }

    func remapped(_ slots: [Int: Int]) -> Self {
        Self(manual: Set(manual.compactMap { slots[$0] }), pinned: Set(pinned.compactMap { slots[$0] }))
    }
}

/// Что играло — для «Продолжить с прошлого раза» (`general.restore`, как Windows `player_state`):
/// очередь, порядок, позиция в порядке и секунда трека. Тот же тип идёт в «сейчас играет» (`NowPush`) и в итоги.
struct PlaybackSnapshot: Equatable, Sendable {
    var tracks: [Track]
    var order: [Int]
    var pos: Int
    var position: Double
    /// Название источника очереди («Любимые», «Sonar Mix»…).
    var context: String
    var shuffle: Bool
    var repeatMode: RepeatMode
    /// Уникальные ref для чтения прежними версиями. Новая версия использует
    /// индексы в tracks, включая пустой набор. nil означает старый снимок.
    var autoRefs: [String]
    var source: SnapshotSource = .queue
    var autoIndices: [Int]? = nil
    var playlistQueue: PlaylistQueue? = nil
    var origin: PlaybackOrigin? = nil
    var privacy: PlaybackPrivacy? = nil
    var marks = QueueMarks()

    /// После выхода из режима на новом треке можно сохранить только его.
    /// Состав, позиция в очереди и источник вновь доступны с новой очереди.
    func publicSnapshot(at mark: UInt64?) -> PlaybackSnapshot? {
        guard let mark, let privacy, privacy.permits(mark) else { return nil }
        guard privacy.queue == mark else {
            guard var single = restored(.track) else { return nil }
            single.context = ""
            single.origin = nil
            single.privacy = nil
            return single
        }
        var copy = self
        copy.privacy = nil
        return copy
    }

    var automatic: Set<Int> {
        if let autoIndices { return Set(autoIndices) }
        return QueueAutoplay.unambiguous(refs: tracks.map(\.ref), legacy: autoRefs)
    }

    var current: Track? {
        order.indices.contains(pos) && tracks.indices.contains(order[pos]) ? tracks[order[pos]] : nil
    }

    /// Что вернуть по настройке: `none` — ничего, `track` — только трек (с той же секунды), `queue` — всё.
    /// Битый снимок (индексы мимо списка) — nil.
    func restored(_ mode: RestoreMode) -> PlaybackSnapshot? {
        guard order.allSatisfy({ tracks.indices.contains($0) }), let current else { return nil }
        switch mode {
        case .none:
            return nil
        case .track:
            // шаффл и повтор остаются как были (как на Windows): меняется только состав очереди
            return PlaybackSnapshot(tracks: [current], order: [0], pos: 0, position: position, context: context,
                                    shuffle: shuffle, repeatMode: repeatMode, autoRefs: [],
                                    playlistQueue: playlistQueue?.remapped([order[pos]: 0], single: true),
                                    origin: origin?.remapped([order[pos]: 0]), privacy: privacy)
        case .queue:
            return self
        }
    }

    /// Как на Windows и Android: до 2000 вхождений оставляем целиком. В длинной очереди
    /// оставляем 50 прошлых и заполняем окно следующими; у конца добираем предыдущие.
    func trimmed(limit: Int = 2000) -> PlaybackSnapshot {
        guard order.indices.contains(pos) else { return self }
        let limit = max(1, min(2000, limit))
        let past = min(50, (limit - 1) / 2)
        let from = max(0, min(pos - past, order.count - limit))
        let to = min(order.count, from + limit)
        let kept = Array(order[from ..< to])
        // переиндексируем: в списке только треки, которые остались в порядке (их взаимный порядок прежний)
        var remap: [Int: Int] = [:]
        var list: [Track] = []
        for index in Set(kept).sorted() {
            remap[index] = list.count
            list.append(tracks[index])
        }
        let indices = automatic.compactMap { remap[$0] }.sorted()
        let refs = list.map(\.ref)
        let legacy = QueueAutoplay.unambiguous(refs: refs, legacy: indices.map { refs[$0] })
        return PlaybackSnapshot(tracks: list, order: kept.map { remap[$0]! }, pos: pos - from, position: position,
                                context: context, shuffle: shuffle, repeatMode: repeatMode,
                                autoRefs: legacy.sorted().map { refs[$0] }, source: source, autoIndices: indices,
                                playlistQueue: playlistQueue?.remapped(remap), origin: origin?.remapped(remap), marks: marks.kept(in: order).remapped(remap))
    }
}

/// Что делать с очередью в памяти, когда сменился ключ аккаунта (id пользователя, без входа `local`). Одно правило на
/// трёх платформах (Windows `accountChange` в `snapshot.ts`, Android): менять во всех местах.
/// `none` — тот же ключ; `adopt` — раньше ключа не было, аккаунт занимает очередь; `keep` — `local → пользователь`:
/// очередь остаётся, музыка не прерывается, дальше пишем под новым id (снимок `local` стирается);
/// `reset` — другой пользователь или выход: стоп, очередь прочь, снимки прежнего стёрты.
enum AccountChange: Equatable, Sendable {
    case none, adopt, keep, reset

    nonisolated static func decide(prev: String?, next: String?) -> AccountChange {
        guard let next, prev != next else { return .none }
        guard let prev else { return .adopt }
        return prev == PlaybackSnapshotStore.localAccount ? .keep : .reset
    }
}

/// Ответ `PlaybackSnapshotStore.load`: ячейки с битой суммой уже отброшены (nil), `attempts` — до увеличения.
struct SnapshotLoad: Equatable, Sendable {
    var cur: String?
    var prev: String?
    var curSeq: Int64?
    var attempts: Int
    /// На диске уже что-то лежало (даже битое) — старый файл `player-state.json` тогда не нужен.
    var existed: Bool

    init(cur: String? = nil, prev: String? = nil, curSeq: Int64? = nil, attempts: Int = 0, existed: Bool = false) {
        self.cur = cur
        self.prev = prev
        self.curSeq = curSeq
        self.attempts = attempts
        self.existed = existed
    }
}

/// Тело снимка v2 на диске (JSON). Треки — без `url` (временный адрес потока) и без секретов в адресах картинок.
enum SnapshotCodec {
    static let version = 2
    /// Тело больше не принимаем и не пишем.
    static let maxBodyBytes = 4 * 1024 * 1024

    private struct Body: Codable {
        var v: Int
        var account: String
        var seq: Int64
        var savedAt: Int64
        var tracks: [Track]
        var order: [Int]
        var pos: Int
        var position: Double
        var contextTitle: String
        var shuffle: Bool
        var repeatMode: RepeatMode
        var autoRefs: [String]
        var source: String?
        var autoIndices: [Int]?
        var playlistQueue: PlaylistQueue?
        var origin: PlaybackOrigin?
        var marks: QueueMarks?
    }

    /// Параметры адреса вроде токена или подписи — в снимок не идут.
    private static let secretParam = try! NSRegularExpression(pattern: "token|sig|key|auth|secret|session|password|jwt",
                                                              options: .caseInsensitive)

    private static func isSecret(_ text: String) -> Bool {
        secretParam.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)) != nil
    }

    static func stripSecrets(_ url: String?) -> String? {
        guard let url, !url.isEmpty else { return nil }
        if var parts = URLComponents(string: url), parts.scheme != nil {
            guard let items = parts.queryItems, items.contains(where: { isSecret($0.name) }) else { return url }
            let kept = items.filter { !isSecret($0.name) }
            parts.queryItems = kept.isEmpty ? nil : kept
            return parts.string
        }
        // не абсолютный адрес: с параметрами, похожими на секрет, выбрасываем всё после «?»
        guard let q = url.firstIndex(of: "?") else { return url }
        return isSecret(String(url[q...])) ? String(url[..<q]) : url
    }

    /// Трек для снимка: без временного адреса потока и секретов в адресах картинок.
    static func sanitized(_ track: Track) -> Track {
        var out = track
        out.url = nil
        out.coverURL = stripSecrets(track.coverURL)
        out.artists = track.artists.map { ArtistRef(ref: $0.ref, name: $0.name, avatarURL: stripSecrets($0.avatarURL)) }
        return out
    }

    /// Состояние плеера → тело (строка JSON). Пустая или битая очередь — nil (писать нечего). Окно вокруг текущего,
    /// позиция не дальше длины трека (AVPlayer иногда насчитывает больше — парсер такое отвергает).
    static func encode(_ snapshot: PlaybackSnapshot, account: String, seq: Int64, savedAt: Date) -> String? {
        try? encodeFitting(snapshot, account: account, seq: seq, savedAt: savedAt)
    }

    enum EncodingError: Error, Equatable { case invalidSnapshot, tooLarge }

    /// nil — нет очереди; ошибка — запись не состоялась, старую ячейку не трогать.
    /// На обычном пути кодируем один раз. Если тело не влезло, выбираем наибольшее
    /// непрерывное окно вокруг текущего вхождения, помещающееся в те же 4 МиБ.
    static func encodeFitting(_ snapshot: PlaybackSnapshot, account: String, seq: Int64, savedAt: Date) throws -> String? {
        guard !account.isEmpty, !snapshot.order.isEmpty else { return nil }
        // Границы проверяем до переиндексации; остальные правила — те же, что при чтении.
        guard seq >= 0, snapshot.current != nil,
              snapshot.order.allSatisfy({ snapshot.tracks.indices.contains($0) }) else { throw EncodingError.invalidSnapshot }
        var whole = snapshot.trimmed()
        whole.tracks = whole.tracks.map(sanitized)
        guard let current = whole.current else { throw EncodingError.invalidSnapshot }
        let limit = current.durationMs > 0 ? Double(current.durationMs) / 1000 : .infinity
        whole.position = whole.position.isFinite ? min(max(0, whole.position), limit) : 0
        guard validated(whole) != nil else { throw EncodingError.invalidSnapshot }
        let encoder = JSONEncoder()
        let timestamp = Int64(savedAt.timeIntervalSince1970 * 1000)
        func fitted(_ window: PlaybackSnapshot) throws -> String? {
            let body = Body(v: version, account: account, seq: seq, savedAt: timestamp,
                            tracks: window.tracks, order: window.order, pos: window.pos, position: window.position,
                            contextTitle: window.context, shuffle: window.shuffle, repeatMode: window.repeatMode,
                            autoRefs: window.autoRefs, source: window.source.rawValue, autoIndices: window.autoIndices,
                            playlistQueue: window.playlistQueue, origin: window.origin?.validated(count: window.tracks.count),
                            marks: window.marks == QueueMarks() ? nil : window.marks)
            let data = try encoder.encode(body)
            return data.count <= maxBodyBytes ? String(decoding: data, as: UTF8.self) : nil
        }
        if let result = try fitted(whole) { return result }
        var low = 1, high = whole.order.count - 1
        var best: String?
        while low <= high {
            let mid = low + (high - low) / 2
            if let result = try fitted(whole.trimmed(limit: mid)) {
                best = result
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        guard let best else { throw EncodingError.tooLarge }
        return best
    }

    /// Строка из хранилища → проверенный снимок. Не тот формат, чужой аккаунт, выход за границы, битый JSON — nil.
    static func parse(_ raw: String?, account: String) -> PlaybackSnapshot? {
        guard let raw, !raw.isEmpty, let data = raw.data(using: .utf8),
              let body = try? JSONDecoder().decode(Body.self, from: data),
              body.v == version, body.account == account, body.seq >= 0 else { return nil }
        let snapshot = PlaybackSnapshot(tracks: body.tracks.map(sanitized), order: body.order, pos: body.pos,
                                        position: body.position, context: body.contextTitle, shuffle: body.shuffle,
                                        repeatMode: body.repeatMode, autoRefs: body.autoRefs,
                                        source: body.source.flatMap(SnapshotSource.init(rawValue:)) ?? .queue,
                                        autoIndices: body.autoIndices, playlistQueue: body.playlistQueue,
                                        origin: body.origin?.validated(count: body.tracks.count), marks: body.marks ?? QueueMarks())
        return validated(snapshot)
    }

    /// Границы: треки с `ref` и неотрицательной длиной, порядок — несовпадающие индексы в списке, позиция — в порядке,
    /// секунда — от нуля до длины текущего трека.
    static func validated(_ snapshot: PlaybackSnapshot) -> PlaybackSnapshot? {
        let n = snapshot.tracks.count
        guard n > 0, snapshot.tracks.allSatisfy({ !$0.ref.isEmpty && $0.durationMs >= 0 }),
              !snapshot.order.isEmpty, snapshot.order.count <= n,
              snapshot.order.allSatisfy({ $0 >= 0 && $0 < n }), Set(snapshot.order).count == snapshot.order.count,
              snapshot.order.indices.contains(snapshot.pos), let current = snapshot.current,
              snapshot.position.isFinite, snapshot.position >= 0,
              current.durationMs == 0 || snapshot.position <= Double(current.durationMs) / 1000 else { return nil }
        guard snapshot.playlistQueue?.valid(count: n) != false, snapshot.marks.kept(in: snapshot.order) == snapshot.marks else { return nil }
        if let indices = snapshot.autoIndices {
            let rows = Set(indices)
            guard rows.count == indices.count, rows.isSubset(of: snapshot.order) else { return nil }
        }
        return snapshot
    }
}

/// Выбор снимка при запуске и «Продолжить с прошлого раза».
enum SnapshotPick {
    /// Столько незавершённых восстановлений подряд — и очередь не поднимаем, чистим снимки.
    static let maxAttempts = 2

    struct Picked: Equatable {
        var snapshot: PlaybackSnapshot?
        /// Восстановление уже падало дважды — снимки аккаунта чистим, стартуем без восстановления.
        var clear: Bool
    }

    /// Первая попытка (`attempts` 0) — свежий (`cur`), он битый — предыдущий (`prev`); прошлая попытка не дошла до конца
    /// (`attempts` 1) — предыдущий; второй сбой подряд — никакой и очистка.
    static func pick(_ load: SnapshotLoad, account: String) -> Picked {
        if load.attempts >= maxAttempts { return Picked(snapshot: nil, clear: true) }
        let prev = { SnapshotCodec.parse(load.prev, account: account) }
        if load.attempts == 1 { return Picked(snapshot: prev(), clear: false) }
        return Picked(snapshot: SnapshotCodec.parse(load.cur, account: account) ?? prev(), clear: false)
    }

    /// Старый путь (`player-state.json`) — одноразовая миграция: только пока флаг не поставлен и снимков ещё не было.
    static func useLegacyRestore(_ load: SnapshotLoad, legacyDone: Bool) -> Bool {
        !legacyDone && !load.existed
    }
}

/// Очередь для восстановления: недоступный текущий заменяется ближайшим доступным, в офлайне остаётся только локальное.
enum SnapshotRestore {
    struct Queue: Equatable, Sendable {
        var tracks: [Track]
        var order: [Int]
        var pos: Int
        /// Текущим стал другой трек (прежний недоступен) — секунду внутри него переносить нельзя.
        var moved: Bool
        var automatic: Set<Int> = []
        var playlistQueue: PlaylistQueue? = nil
        var origin: PlaybackOrigin? = nil
        var marks = QueueMarks()
    }

    /// Ближайшая доступная позиция: сама, потом вперёд, потом назад. Никого нет — nil. Ничего не удаляет.
    static func nearestAvailable<T>(_ list: [T], pos: Int, isAvailable: (T) -> Bool) -> Int? {
        if list.indices.contains(pos), isAvailable(list[pos]) { return pos }
        var i = max(pos + 1, 0)
        while i < list.count {
            if isAvailable(list[i]) { return i }
            i += 1
        }
        i = min(pos, list.count) - 1
        while i >= 0 {
            if isAvailable(list[i]) { return i }
            i -= 1
        }
        return nil
    }

    /// Очередь для восстановления. В сети ничего не удаляем; в офлайне недоступные треки уходят из очереди, индексы и
    /// порядок пересчитываются. Некого играть в офлайне — nil; в сети остаёмся на прежнем месте.
    static func queue(tracks: [Track], order: [Int], pos: Int, offline: Bool, automatic: Set<Int> = [], playlistQueue: PlaylistQueue? = nil,
                      origin: PlaybackOrigin? = nil, marks: QueueMarks = .init(), isAvailable: (Track) -> Bool) -> Queue? {
        guard order.indices.contains(pos), order.allSatisfy({ tracks.indices.contains($0) }) else { return nil }
        // Выбор и фильтрация видят одно состояние индекса даже при обновлении загрузок.
        let local = offline ? tracks.map(isAvailable) : []
        let at = nearestAvailable(order, pos: pos) { offline ? local[$0] : isAvailable(tracks[$0]) }
        if at == nil, offline { return nil }
        let target = at ?? pos
        guard offline else { return Queue(tracks: tracks, order: order, pos: target, moved: target != pos, automatic: automatic, playlistQueue: playlistQueue, origin: origin, marks: marks.kept(in: order)) }
        var remap: [Int: Int] = [:]
        var kept: [Track] = []
        for (index, track) in tracks.enumerated() where local[index] {
            remap[index] = kept.count
            kept.append(track)
        }
        let newOrder = order.compactMap { remap[$0] }
        guard order.indices.contains(target), let now = remap[order[target]], let newPos = newOrder.firstIndex(of: now) else { return nil }
        return Queue(tracks: kept, order: newOrder, pos: newPos, moved: target != pos,
                     automatic: Set(automatic.compactMap { remap[$0] }), playlistQueue: playlistQueue?.remapped(remap),
                     origin: origin?.remapped(remap), marks: marks.kept(in: order).remapped(remap))
    }
}
