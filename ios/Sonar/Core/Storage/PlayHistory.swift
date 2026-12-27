import Foundation
import Observation

// Зеркало — Android `core/history/PlayHistory.kt` (там же `PlaySignal`, `Taste`): менять в обоих местах.

/// Сигнал прослушивания — короткая запись для вкуса волны и подборок (аналог строк `plays` и `skips`
/// в `docs/DB.md`; когда появится SQLite — переедут туда).
struct PlaySignal: Codable, Equatable, Sendable {
    enum Kind: String, Codable, Sendable {
        /// Засчитано прослушивание: ≥ min(30 с, половины трека) — SPEC §3.8.
        case play
        /// Дослушан (оценка исхода ≥ +1, f ≥ 0.8).
        case finish
        /// Пропущен вручную с минусом.
        case skip
    }

    var ref: String
    /// Артисты трека (`Track.artistKeys`), первый — главный.
    var artists: [String]
    var kind: Kind
    /// Для пропуска — |оценка| (0.4 / 1); для остальных — 1.
    var weight: Double
    var at: Date
}

/// Вкус по истории и Любимым: кого слушаешь, кого пропускаешь (с затуханием) — для волны и «Для вас».
/// Упрощённый `store/wave.rs` `taste()`: окно 180 дней, полураспад 30 дней.
struct Taste: Sendable, Equatable {
    /// Артисты из Любимых.
    var likedArtists: Set<String> = []
    var starterRefs: Set<String> = []
    /// Артист → плюсы с затуханием (прослушивание 0.4, дослушанное — ещё 0.6).
    var plays: [String: Double] = [:]
    /// Артист → минусы с затуханием (|оценка| пропуска).
    var skips: [String: Double] = [:]
    /// Трек → штраф за его собственные пропуски.
    var trackSkips: [String: Double] = [:]
    /// «Чаще» (+1) / «Реже» (−1) по артисту — экран «Вкус» (`ArtistPrefs`), ставит волна перед подбором.
    var artistPref: [String: Double] = [:]
    /// Свои теги настроения трека (`LibraryStore.moods`) — волна верит им сильнее жанра (`WaveMath.moodScore`).
    var ownMoods: [String: [String]] = [:]

    static let windowDays = 180.0
    static let halfLifeDays = 30.0

    /// Знакомый артист: лайкнут или его слушали (по любому из артистов трека).
    func isKnown(_ track: Track) -> Bool {
        track.artists.contains { starterRefs.contains($0.ref) } || track.artistKeys.contains { likedArtists.contains($0) || (plays[$0] ?? 0) > 0 }
    }

    /// Признак «Чаще / Реже» трека: «Чаще» любого из соавторов перебивает «Реже» (`wave.rs` `pref_of`).
    func pref(_ track: Track) -> Double {
        let all = track.artistKeys.compactMap { artistPref[$0] }
        if all.contains(where: { $0 > 0 }) { return 1 }
        return all.contains(where: { $0 < 0 }) ? -1 : 0
    }

    func likesArtist(_ track: Track) -> Bool {
        track.artistKeys.contains { likedArtists.contains($0) }
    }

    /// Отношение к артисту −1…1: лучший из артистов трека, (плюсы − минусы) / (плюсы + минусы + 2).
    /// Вместо Томпсона Rust — без случайности, шум добавляет сама волна.
    func affinity(_ track: Track) -> Double {
        track.artistKeys.map { key in
            let pos = plays[key] ?? 0
            let neg = skips[key] ?? 0
            return (pos - neg) / (pos + neg + 2)
        }.max() ?? 0
    }

    static func build(signals: [PlaySignal], liked: [Track], now: Date) -> Taste {
        var taste = Taste()
        for track in liked { taste.likedArtists.formUnion(track.artistKeys) }
        for signal in signals {
            let days = now.timeIntervalSince(signal.at) / 86_400
            guard days < windowDays else { continue }
            let w = pow(0.5, max(0, days) / halfLifeDays)
            switch signal.kind {
            case .play:
                for key in signal.artists { taste.plays[key, default: 0] += 0.4 * w }
            case .finish:
                for key in signal.artists { taste.plays[key, default: 0] += 0.6 * w }
            case .skip:
                for key in signal.artists { taste.skips[key, default: 0] += signal.weight * w }
                taste.trackSkips[signal.ref, default: 0] += signal.weight * w
            }
        }
        return taste
    }
}

/// История прослушиваний на телефоне: «Недавнее» на Главной (уникальные по ref, новые первыми, до 100)
/// и сигналы для волны — прослушал / дослушал / пропустил. JSON в Application Support, как
/// `LibraryStore`. Прослушивание засчитывается, как в Windows `plays`: ≥ min(30 с, половины трека)
/// (`QueueMath.countsAsPlay`) — плеер зовёт `record`, как только порог пройден.
@MainActor
@Observable
final class PlayHistory {
    static let shared: PlayHistory = {
        let history = PlayHistory()
        history.log = .shared
        return history
    }()

    static let recentLimit = 100
    static let signalLimit = 5000

    /// Недавно игравшие, новые первыми.
    var recent: [Track] { snapshot?.recent ?? [] }
    var signals: [PlaySignal] { snapshot?.signals ?? [] }

    private final class Snapshot: Codable {
        var recent: [Track] = []
        var signals: [PlaySignal] = []
    }

    @ObservationIgnored private let archive: ListeningArchive<Snapshot>
    @ObservationIgnored private var prepared = 0
    private var revision = 0
    @ObservationIgnored private let now: () -> Date
    private let session: PrivateSession
    /// Журнал для «Статистики» (`PlayLog`): у `shared` — общий, в тестах — свой или нет.
    @ObservationIgnored var log: PlayLog?

    init(file: URL? = nil, owner: (@MainActor () -> ListeningOwner)? = nil,
         session: PrivateSession = .shared, now: @escaping () -> Date = Date.init) {
        self.session = session
        archive = ListeningArchive(file: file, name: "history.json", owner: owner, empty: Snapshot.init)
        self.now = now
    }

    private var snapshot: Snapshot? {
        _ = revision
        guard let value = archive.snapshot else { return nil }
        if prepared != archive.generation {
            prepared = archive.generation
            // Восстановление журнала только из истории той же области до первой новой записи.
            if !value.signals.isEmpty { log?.backfill(signals: value.signals, recent: value.recent) }
        }
        return value
    }

    // MARK: - Запись

    /// Трек засчитан как прослушанный: наверх «Недавнего» и сигнал `play`.
    func record(_ track: Track, spans: [PlaySpan]? = nil, privacy: PlaybackPrivacy? = nil) {
        guard !session.active, privacy?.permits(session.mark) != false, let value = snapshot else { return }
        value.recent.removeAll { $0.ref == track.ref }
        value.recent.insert(track, at: 0)
        if value.recent.count > Self.recentLimit { value.recent.removeLast(value.recent.count - Self.recentLimit) }
        let date = now()
        log?.started(track, at: date, listenedMs: min(30_000, track.durationMs > 0 ? track.durationMs / 2 : 30_000), spans: spans)
        append(PlaySignal(ref: track.ref, artists: track.artistKeys, kind: .play, weight: 1, at: date), to: value)
    }

    /// Дослушан (f ≥ 0.8).
    func finished(_ track: Track) {
        guard !session.active, let value = snapshot else { return }
        append(PlaySignal(ref: track.ref, artists: track.artistKeys, kind: .finish, weight: 1, at: now()), to: value)
    }

    /// Пропущен вручную с минусом. reward — оценка исхода (−1 ранний, −0.4 мягкий).
    func skipped(_ track: Track, reward: Double = -1) {
        guard !session.active, reward < 0, let value = snapshot else { return }
        append(PlaySignal(ref: track.ref, artists: track.artistKeys, kind: .skip, weight: min(2, -reward), at: now()), to: value)
    }

    /// Трек сменился: записать дослушанный или пропуск по оценке исхода. Вернёт полную оценку (с лайком
    /// и 👎) — её берёт волна. Само прослушивание пишет `record`, не это.
    @discardableResult
    func ended(_ track: Track, listenedMs: Int, manualSkip: Bool, liked: Bool = false, disliked: Bool = false,
               spans: [PlaySpan]? = nil, recorded: Bool = true, privacy: PlaybackPrivacy? = nil) -> Double {
        guard !session.active, privacy?.permits(session.mark) != false else { return 0 }
        if recorded { log?.ended(track, listenedMs: listenedMs, now: now(), spans: spans) }
        let plain = Outcome.reward(listenedMs: listenedMs, durationMs: track.durationMs, manualSkip: manualSkip)
        if plain >= 1 {
            finished(track)
        } else if manualSkip, plain < 0 {
            skipped(track, reward: plain)
        }
        return Outcome.reward(listenedMs: listenedMs, durationMs: track.durationMs, manualSkip: manualSkip, liked: liked, disliked: disliked)
    }

    /// Убрать из «Недавнего» (меню трека) — сигналы вкуса остаются.
    func removeRecent(_ ref: String) {
        guard let value = snapshot else { return }
        value.recent.removeAll { $0.ref == ref }
        save(value)
    }

    /// Очистить историю целиком (Хранилище).
    func clear() {
        log?.clear()
        guard let value = snapshot else { return }
        value.recent = []
        value.signals = []
        save(value)
    }

    private func append(_ signal: PlaySignal, to value: Snapshot) {
        value.signals.append(signal)
        let cutoff = now().addingTimeInterval(-Taste.windowDays * 86_400)
        if let first = value.signals.first, first.at < cutoff { value.signals.removeAll { $0.at < cutoff } }
        if value.signals.count > Self.signalLimit { value.signals.removeFirst(value.signals.count - Self.signalLimit) }
        save(value)
    }

    private func save(_ value: Snapshot) {
        archive.save(value, encoder: JSONEncoder())
        revision &+= 1
        onChange?()
    }

    /// Новое прослушивание или очистка — синк отправит прослушивания (`POST /plays`, `SyncService`).
    @ObservationIgnored var onChange: (@MainActor () -> Void)?

    // MARK: - Чтение

    /// Все треки, которые хоть раз играли (то, что помнит история), — «Свежее» берёт только то, чего здесь нет.
    func allPlayedRefs() -> Set<String> {
        Set(signals.lazy.filter { $0.kind == .play }.map(\.ref))
    }

    /// Слушали за последние days дней — волна их не повторяет.
    func playedRefs(withinDays days: Double) -> Set<String> {
        let cutoff = now().addingTimeInterval(-days * 86_400)
        return Set(signals.lazy.filter { $0.kind == .play && $0.at >= cutoff }.map(\.ref))
    }

    /// Последние дослушанные, уникальные, новые первыми.
    func finishedRefs(limit: Int) -> [String] {
        var out: [String] = []
        for signal in signals.reversed() where signal.kind == .finish && !out.contains(signal.ref) {
            out.append(signal.ref)
            if out.count >= limit { break }
        }
        return out
    }

    func taste(liked: [Track]) -> Taste {
        Taste.build(signals: signals, liked: liked, now: now())
    }
}
