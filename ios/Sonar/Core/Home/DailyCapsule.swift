import Foundation

// Android — core/home/DailyCapsule.kt, менять в обоих местах.
/// До 15 треков. В каждой пятерке сначала два давних любимых, два открытия и один случайный.
/// Новые исполнители идут раньше повторных; если одна доля пуста, добираем из остальных.
/// **Правила менять в обоих местах** — ПК `windows/src/lib/daily-capsule.ts`, общий пример
/// `windows/src/lib/daily-capsule.fixture.json`.
enum DailyCapsule {
    static let size = 15
    private static let groupSize = 5
    static let staleCount = 2
    static let nearCount = 2
    /// Первые треки «Открытий» уже видны в соседней подборке.
    static let visibleNearCount = 4
    static let randomCount = 1
    /// Из скольких самых давних любимых выбираем.
    static let staleWindow = 20
    /// «Давно не играл» — дольше стольких дней (или ни разу).
    static let staleDays = 30
    private static let dayMs = 86_400_000

    enum Slot: String, Codable, Sendable {
        case stale, near, random
    }

    struct Item: Equatable, Sendable {
        let track: DuoTrack
        let slot: Slot
    }

    static func seed(_ day: String) -> String { "capsule|\(day)" }

    /// `stale` — Любимые, самые давно игравшие первыми; `near` — новое рядом со вкусом; `pool` — медиатека
    /// и история; `never` — имена с «Никогда».
    static func pick(day: String, stale: [DuoTrack], near: [DuoTrack], pool: [DuoTrack], never: [String],
                     avoidNear: Set<String> = []) -> [Item] {
        let blocked = Set(never.map(DuoMix.key).filter { !$0.isEmpty })
        let ok = { (t: DuoTrack) in !t.ref.isEmpty && !blocked.contains(DuoMix.key(t.artist)) }
        let next = DuoMix.rng(DuoMix.fnv1a(seed(day)))
        let staleList = DuoMix.shuffled(Array(stale.filter(ok).prefix(staleWindow)), next)
        let shuffledNear = DuoMix.shuffled(near.filter(ok), next)
        // Мягкий приоритет внутри той же доли: сохраняем дату, случайный
        // порядок, правило разных артистов и возможность добора при нехватке.
        let nearList = shuffledNear.filter { !avoidNear.contains($0.ref) }
            + shuffledNear.filter { avoidNear.contains($0.ref) }
        let poolList = DuoMix.shuffled(pool.filter(ok), next)

        var out: [Item] = []
        var refs = Set<String>()
        var artists = Set<String>()
        func take(_ end: Int, _ list: [DuoTrack], _ slot: Slot, _ limit: Int, _ oneEach: Bool) {
            var taken = 0
            for t in list {
                if out.count >= end || taken >= limit { return }
                let k = DuoMix.key(t.artist)
                if refs.contains(t.ref) || (oneEach && artists.contains(k)) { continue }
                refs.insert(t.ref)
                artists.insert(k)
                out.append(Item(track: t, slot: slot))
                taken += 1
            }
        }
        for end in stride(from: groupSize, through: size, by: groupSize) {
            for oneEach in [true, false] {
                take(end, staleList, .stale, staleCount, oneEach)
                take(end, nearList, .near, nearCount, oneEach)
                take(end, poolList, .random, randomCount, oneEach)
                take(end, staleList, .stale, groupSize, oneEach)
                take(end, nearList, .near, groupSize, oneEach)
                take(end, poolList, .random, groupSize, oneEach)
            }
            if out.count < end { break }
        }
        return out
    }

    /// Любимые, давно не игравшие: не игравшие ни разу — первыми (в порядке Любимых), потом по давности;
    /// игравшие позже `now - days` — мимо. `last` — момент последнего прослушивания, мс.
    static func staleOrder(liked: [Track], last: (String) -> Int?, now: Int, days: Int = staleDays) -> [Track] {
        let border = now - days * dayMs
        let rows = liked.enumerated().compactMap { i, t -> (track: Track, at: Int, i: Int)? in
            let at = last(t.ref)
            if let at, at > border { return nil }
            return (t, at ?? Int.min, i)
        }
        return rows.sorted { $0.at != $1.at ? $0.at < $1.at : $0.i < $1.i }.map(\.track)
    }

    /// День `YYYY-MM-DD` по местному времени.
    static func day(_ date: Date, calendar: Calendar = .current) -> String {
        let c = calendar.dateComponents([.year, .month, .day], from: date)
        return String(format: "%04d-%02d-%02d", c.year ?? 0, c.month ?? 0, c.day ?? 0)
    }
}

/// Капсула на телефоне: считается раз в день и лежит в `Sonar/capsule.json`, чтобы не скакать при каждом
/// открытии Главной. Пересчёт — новый день, недобор или появились «Открытия», которых утром не было.
@MainActor
@Observable
final class CapsuleStore {
    static let shared = CapsuleStore()

    private struct Saved: Codable {
        var day: String
        var tracks: [Track]
        var slots: [DailyCapsule.Slot]
        var correction: UUID?
    }

    private var saved = Saved(day: "", tracks: [], slots: [])
    @ObservationIgnored private let file: URL?
    @ObservationIgnored private let sourceFile: URL
    @ObservationIgnored private let now: () -> Date
    @ObservationIgnored private let owner: (() -> ListeningOwner)?
    @ObservationIgnored private let journal: PlayLog?
    private var loaded: RecommendationScope?
    private var scope: RecommendationScope {
        RecommendationScope(source: sourceFile, scoped: file == nil || owner != nil, owner: owner, log: journal)
    }

    var tracks: [Track] { loaded == scope ? saved.tracks : [] }

    init(file: URL? = nil, owner: (() -> ListeningOwner)? = nil, journal: PlayLog? = nil, now: @escaping () -> Date = Date.init) {
        self.file = file
        self.sourceFile = file ?? ListeningOwner.root.appendingPathComponent("capsule.json")
        self.owner = owner
        self.journal = journal ?? (file == nil ? .shared : nil)
        self.now = now
        if file != nil {
            self.journal?.prepareRecommendationVersion()
            select(scope)
        }
    }

    private func select(_ state: RecommendationScope) {
        guard loaded != state else { return }
        loaded = state
        saved = Saved(day: "", tracks: [], slots: [])
        if let file = state.file, let data = try? Data(contentsOf: file),
           let value = try? JSONDecoder().decode(Saved.self, from: data), value.correction == state.version {
            saved = value
        }
    }

    /// Почему трек в капсуле — подпись в списке.
    func note(for ref: String, feed: HomeFeed = .shared) -> String {
        guard let i = tracks.firstIndex(where: { $0.ref == ref }), i < saved.slots.count else { return "" }
        switch saved.slots[i] {
        case .stale: return t("Из Любимых — давно не играл")
        case .near:
            let why = feed.reason(for: ref)
            return why.isEmpty ? t("Новое рядом с твоим вкусом") : why
        case .random: return t("Случайный из твоей медиатеки")
        }
    }

    /// Освежить, если пора; данные — Любимые, журнал, «Открытия» Главной и «Никогда».
    func refresh(library: LibraryStore = .shared, feed: HomeFeed = .shared, history recent: PlayHistory = .shared,
                 log: PlayLog = .shared, settings: SettingsStore = .shared) {
        journal?.prepareRecommendationVersion()
        select(scope)
        guard loaded?.file != nil else { return }
        let today = DailyCapsule.day(now())
        let never = settings.artistPrefs.values.filter { $0.level == .never }.map(\.name)
        let blocked = Set(never.map(DuoMix.key).filter { !$0.isEmpty })
        func eligible(_ t: Track) -> Bool {
            t.available && !library.isDisliked(t.ref) && !blocked.contains(DuoMix.key(t.artist))
                && !t.artists.contains { blocked.contains(DuoMix.key($0.name)) }
        }
        let near = feed.discoveries.filter { eligible($0) && !library.isLiked($0) }
        let hadNear = saved.slots.contains(.near)
        let due = saved.day != today || saved.tracks.count < DailyCapsule.size || (!hadNear && !near.isEmpty)
            || saved.tracks.contains { !eligible($0) }
        guard due else { return }

        let liked = library.liked.filter { eligible($0) }
        let history = SmartHistory(rows: log.recommendationRows.map { (ref: $0.ref, at: Int(($0.at.timeIntervalSince1970 * 1000).rounded())) }, skipped: [])
        let stale = DailyCapsule.staleOrder(liked: liked, last: history.last,
                                            now: Int(now().timeIntervalSince1970 * 1000))
        let pool = liked + recent.recommendationRecent.filter { eligible($0) }
        var byRef: [String: Track] = [:]
        for t in stale + near + pool where byRef[t.ref] == nil { byRef[t.ref] = t }

        let items = DailyCapsule.pick(day: today, stale: stale.map(DuoTrack.init), near: near.map(DuoTrack.init),
                                      pool: pool.map(DuoTrack.init), never: never,
                                      avoidNear: Set(feed.discoveries.prefix(DailyCapsule.visibleNearCount).map(\.ref)))
        let next = Saved(day: today, tracks: items.compactMap { byRef[$0.track.ref] }, slots: items.map(\.slot))
        guard next.day != saved.day || next.tracks.map(\.ref) != saved.tracks.map(\.ref) else { return }
        saved = next
        persist()
    }

    private func persist() {
        guard let loaded, loaded == scope, let file = loaded.file else { return }
        saved.correction = loaded.version
        do {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try JSONEncoder().encode(saved).write(to: file, options: .atomic)
        } catch {
            CrashLog.warn("capsule: не сохранилась — \(error.localizedDescription)")
        }
    }
}
