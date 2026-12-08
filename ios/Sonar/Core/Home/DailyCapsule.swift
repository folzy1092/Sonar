import Foundation

// Android — core/home/DailyCapsule.kt, менять в обоих местах.
/// «Капсула дня»: пять треков на сегодня — два любимых, которые давно не играли, два новых рядом со вкусом
/// (на ПК — соседи по карте исполнителей, на телефоне карты нет — «Открытия» Главной), один случайный из
/// медиатеки. Меняется в полночь по местному времени (сид — дата). От одного исполнителя — один трек, пока
/// хватает выбора; «Никогда» (`wave.artist_prefs`) — мимо; не хватило доли — добиваем остальными.
/// **Правила менять в обоих местах** — ПК `windows/src/lib/daily-capsule.ts`, общий пример
/// `windows/src/lib/daily-capsule.fixture.json`.
enum DailyCapsule {
    static let size = 5
    static let staleCount = 2
    static let nearCount = 2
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
    static func pick(day: String, stale: [DuoTrack], near: [DuoTrack], pool: [DuoTrack], never: [String]) -> [Item] {
        let blocked = Set(never.map(DuoMix.key).filter { !$0.isEmpty })
        let ok = { (t: DuoTrack) in !t.ref.isEmpty && !blocked.contains(DuoMix.key(t.artist)) }
        let next = DuoMix.rng(DuoMix.fnv1a(seed(day)))
        let staleList = DuoMix.shuffled(Array(stale.filter(ok).prefix(staleWindow)), next)
        let nearList = DuoMix.shuffled(near.filter(ok), next)
        let poolList = DuoMix.shuffled(pool.filter(ok), next)

        var out: [Item] = []
        var refs = Set<String>()
        var artists = Set<String>()
        func take(_ list: [DuoTrack], _ slot: Slot, _ limit: Int, _ oneEach: Bool) {
            var taken = 0
            for t in list {
                if out.count >= size || taken >= limit { return }
                let k = DuoMix.key(t.artist)
                if refs.contains(t.ref) || (oneEach && artists.contains(k)) { continue }
                refs.insert(t.ref)
                artists.insert(k)
                out.append(Item(track: t, slot: slot))
                taken += 1
            }
        }
        take(staleList, .stale, staleCount, true)
        take(nearList, .near, nearCount, true)
        take(poolList, .random, randomCount, true)
        for oneEach in [true, false] {
            take(staleList, .stale, size, oneEach)
            take(nearList, .near, size, oneEach)
            take(poolList, .random, size, oneEach)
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
    }

    private var saved = Saved(day: "", tracks: [], slots: [])
    @ObservationIgnored private let file: URL
    @ObservationIgnored private let now: () -> Date

    var tracks: [Track] { saved.tracks }

    init(file: URL? = nil, now: @escaping () -> Date = Date.init) {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        self.file = file ?? base.appendingPathComponent("Sonar/capsule.json")
        self.now = now
        if let data = try? Data(contentsOf: self.file), let s = try? JSONDecoder().decode(Saved.self, from: data) {
            saved = s
        }
    }

    /// Почему трек в капсуле — подпись в списке.
    func note(for ref: String, feed: HomeFeed = .shared) -> String {
        guard let i = saved.tracks.firstIndex(where: { $0.ref == ref }), i < saved.slots.count else { return "" }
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
        let today = DailyCapsule.day(now())
        let near = feed.discoveries.filter { !library.isLiked($0) }
        let hadNear = saved.slots.contains(.near)
        let due = saved.day != today || saved.tracks.count < DailyCapsule.size || (!hadNear && !near.isEmpty)
        guard due else { return }

        let liked = library.liked.filter { !library.isDisliked($0.ref) }
        let history = SmartRunner.history(log)
        let stale = DailyCapsule.staleOrder(liked: liked, last: history.last,
                                            now: Int(now().timeIntervalSince1970 * 1000))
        let pool = liked + recent.recent.filter { !library.isDisliked($0.ref) }
        let never = settings.artistPrefs.values.filter { $0.level == .never }.map(\.name)
        var byRef: [String: Track] = [:]
        for t in stale + near + pool where byRef[t.ref] == nil { byRef[t.ref] = t }

        let items = DailyCapsule.pick(day: today, stale: stale.map(DuoTrack.init), near: near.map(DuoTrack.init),
                                      pool: pool.map(DuoTrack.init), never: never)
        let next = Saved(day: today, tracks: items.compactMap { byRef[$0.track.ref] }, slots: items.map(\.slot))
        guard next.day != saved.day || next.tracks.map(\.ref) != saved.tracks.map(\.ref) else { return }
        saved = next
        persist()
    }

    private func persist() {
        do {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try JSONEncoder().encode(saved).write(to: file, options: .atomic)
        } catch {
            CrashLog.warn("capsule: не сохранилась — \(error.localizedDescription)")
        }
    }
}
