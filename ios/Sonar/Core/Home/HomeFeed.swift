import Foundation
import Observation

/// Раньше home.json и capsule.json лежали вне области журнала. У этих файлов
/// нет проверяемого владельца, поэтому не принимаем их за рекомендации нового входа.
struct RecommendationScope: Equatable, Sendable {
    let session: ListeningSession?
    let source: URL
    let owner: ListeningOwner?
    let correction: PlayLog.RecommendationVersion

    var version: UUID? {
        if case .known(let version) = correction { return version }
        return nil
    }

    // Only on explicit load/save. A new owner or unreadable journal hides prior data immediately.
    var file: URL? {
        guard case .known = correction else { return nil }
        guard let owner else { return source }
        return owner.directory(in: source.deletingLastPathComponent())?.appendingPathComponent(source.lastPathComponent)
    }

    @MainActor init(source: URL, scoped: Bool, owner: (() -> ListeningOwner)?, log: PlayLog?) {
        session = scoped ? .current : nil
        self.source = source
        self.owner = scoped ? (owner?() ?? session?.owner) : nil
        correction = log?.cachedRecommendationVersion ?? .known(nil)
    }
}

// Android — core/home/HomeFeed.kt, менять в обоих местах.
/// Подборки Главной на телефоне (считаются на устройстве, как Windows `home-data.svelte.ts` и
/// `commands.rs` `home_releases`):
/// - «Для вас» — похожее на Любимые и недавнее от привычных артистов и их популярное;
/// - «Открытия» — похожее, но от артистов, которых нет ни в Любимых, ни в истории;
/// - «Релизы» — свежие альбомы и синглы артистов из Любимых (мало — новинки Яндекса).
/// Без 👎 и недоступных. Кэш — JSON в Application Support, сеть — не чаще раза в 6 ч (или force).
@MainActor
@Observable
final class HomeFeed {
    static let ttl: TimeInterval = 6 * 3600

    /// «Для вас».
    var forYou: [Track] { displayed.forYou.filter { !library.isDisliked($0.ref) } }
    /// «Открытия».
    var discoveries: [Track] { displayed.discoveries.filter { !library.isDisliked($0.ref) } }
    /// Почему трек в «Открытиях»: «Похоже на <исполнители затравок>»; нет причины — пусто.
    func reason(for ref: String) -> String {
        guard let seeds = displayed.reasons[ref], !seeds.isEmpty else { return "" }
        return t("Похоже на {list}", ["list": seeds.prefix(3).joined(separator: ", ")])
    }
    /// «Релизы», свежие первыми.
    var releases: [Album] { displayed.releases }
    private var job: UUID?
    var loading: Bool { job != nil && loaded == scope }
    /// Когда подборки обновлялись последний раз.
    var updatedAt: Date? { displayed.at }

    private struct Snapshot: Codable {
        var forYou: [Track] = []
        var discoveries: [Track] = []
        var releases: [Album] = []
        /// «Открытия»: ref → исполнители затравок, которые его советуют.
        var reasons: [String: [String]] = [:]
        var at: Date?
        /// Под какие правила собран (`HomeMath.rulesVersion`): старый снимок (подборки по 20, без добора) освежается сразу.
        var version: Int?
        var correction: UUID?

        init(forYou: [Track] = [], discoveries: [Track] = [], releases: [Album] = [], reasons: [String: [String]] = [:], at: Date? = nil) {
            self.forYou = forYou
            self.discoveries = discoveries
            self.releases = releases
            self.reasons = reasons
            self.at = at
        }

        // старый home.json без reasons читается как есть
        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            forYou = try c.decodeIfPresent([Track].self, forKey: .forYou) ?? []
            discoveries = try c.decodeIfPresent([Track].self, forKey: .discoveries) ?? []
            releases = try c.decodeIfPresent([Album].self, forKey: .releases) ?? []
            reasons = try c.decodeIfPresent([String: [String]].self, forKey: .reasons) ?? [:]
            at = try c.decodeIfPresent(Date.self, forKey: .at)
            version = try c.decodeIfPresent(Int.self, forKey: .version)
            correction = try c.decodeIfPresent(UUID.self, forKey: .correction)
        }

        var isEmpty: Bool { forYou.isEmpty && discoveries.isEmpty && releases.isEmpty }
    }

    private var snapshot = Snapshot()
    // Не сохраняем подборки стартовых артистов в общий файловый кэш: при смене аккаунта сразу видна обычная Главная.
    private var starterSnapshot: (key: String, snapshot: Snapshot)?
    var scope: RecommendationScope {
        RecommendationScope(source: sourceFile, scoped: file == nil || owner != nil, owner: owner, log: history.log)
    }
    private var loaded: RecommendationScope?
    private var displayed: Snapshot {
        guard let loaded, loaded == scope else { return Snapshot() }
        if let starterSnapshot, starterSnapshot.key == starter?.selectedKey { return starterSnapshot.snapshot }
        return snapshot
    }
    @ObservationIgnored private let starter: FirstArtistsStore?
    @ObservationIgnored private let source: MusicSource
    @ObservationIgnored private let library: LibraryStore
    @ObservationIgnored private let history: PlayHistory
    @ObservationIgnored private let file: URL?
    @ObservationIgnored private let sourceFile: URL
    @ObservationIgnored private let owner: (() -> ListeningOwner)?
    @ObservationIgnored private let now: () -> Date
    @ObservationIgnored private let random: () -> Double

    init(source: MusicSource, library: LibraryStore, history: PlayHistory, file: URL? = nil,
         now: @escaping () -> Date = Date.init, random: @escaping () -> Double = { Double.random(in: 0 ..< 1) },
         starter: FirstArtistsStore? = nil, owner: (() -> ListeningOwner)? = nil) {
        self.owner = owner
        self.source = source
        self.library = library
        self.history = history
        self.file = file
        self.sourceFile = file ?? ListeningOwner.root.appendingPathComponent("home.json")
        self.now = now
        self.random = random
        self.starter = starter
        // Explicit files are used by standalone stores/tests; global production store defers I/O to its task.
        if file != nil { selectCurrent() }
    }

    func selectCurrent() {
        history.log?.prepareRecommendationVersion()
        select(scope)
    }

    private func select(_ state: RecommendationScope) {
        guard loaded != state else { return }
        job = nil
        loaded = state
        starterSnapshot = nil
        snapshot = Snapshot()
        if let file = state.file, let data = try? Data(contentsOf: file),
           let saved = try? JSONDecoder().decode(Snapshot.self, from: data), saved.correction == state.version {
            snapshot = saved
        }
    }

    /// Обновить подборки. Без force — только если кэш старше 6 ч или пуст. Нет ни Любимых, ни истории —
    /// пустые ряды (не ошибка). Сеть не ответила совсем — остаётся старое.
    func refresh(force: Bool = false) async {
        selectCurrent()
        let state = scope
        guard state.file != nil, !loading else { return }
        let startKey = starter?.selectedKey
        let liked = library.liked
        let recent = history.recommendationRecent
        let recentArtists = Set(recent.flatMap(\.artists).map(\.ref).filter { !$0.isEmpty })
        let missing = max(0, 3 - recentArtists.count)
        let prefs = starter == nil ? [:] : SettingsStore.shared.artistPrefs
        let selected = Array((starter?.selected ?? []).filter {
            !recentArtists.contains($0.ref) && ArtistPrefs.level(prefs, name: $0.name) != .never
        }.prefix(missing))
        let needsStarter = !selected.isEmpty && starterSnapshot?.key != startKey
        let cached = displayed
        let outdated = (cached.version ?? 0) < HomeMath.rulesVersion
        if !force, !needsStarter, !outdated, let at = cached.at, now().timeIntervalSince(at) < Self.ttl, !cached.isEmpty { return }
        guard !liked.isEmpty || !recent.isEmpty || !selected.isEmpty else {
            snapshot = Snapshot(at: now())
            save()
            return
        }
        let token = UUID()
        job = token
        defer { if job == token { job = nil } }
        func current() -> Bool {
            !Task.isCancelled && job == token && scope == state && startKey == starter?.selectedKey
        }

        let chosen = await starter?.samples(for: selected, disliked: library.disliked) ?? []
        guard current() else { return }
        let baseSeeds = HomeMath.seeds(liked: liked, recent: recent, random: random)
        let seeds = chosen.map { $0.track.ref } + baseSeeds.filter { ref in !chosen.contains { $0.track.ref == ref } }
        let baseArtists = WaveMath.favoriteArtistRefs(liked: liked, recent: recent, limit: HomeMath.topArtists)
        let artists = chosen.map { $0.artist.ref } + baseArtists.filter { ref in !chosen.contains { $0.artist.ref == ref } }
        let releaseArtists = WaveMath.favoriteArtistRefs(liked: liked, recent: recent, limit: 12)
        let source = source
        // запросов теперь больше (12 + 8 + 12) — не больше 6 разом, у сервисов лимиты
        async let similarLists = concurrentMap(seeds, limit: HomeMath.parallel) { try await source.similar(to: $0, limit: HomeMath.similarPerSeed) }
        async let topLists = concurrentMap(artists, limit: HomeMath.parallel) { try await source.artistTop($0, limit: HomeMath.topPerArtist) }
        async let albumLists = concurrentMap(releaseArtists, limit: HomeMath.parallel) { try await source.artistAlbums($0) }
        let (rawSimilar, tops, albums) = await (similarLists, topLists, albumLists)
        guard current() else { return }
        // хвост выдачи (перезаливы, треки на десяток прослушиваний) — не вкус, чистим до отбора
        let similar = rawSimilar.map { $0.map { HomeMath.cleanPool($0.filter { ArtistPrefs.level(prefs, track: $0) != .never }) } }

        let answered = (similar + tops).contains { $0 != nil } || albums.contains { $0 != nil }
        guard answered else { return }

        var exclude = Set(liked.map(\.ref)).union(recent.map(\.ref))
        exclude.formUnion(library.disliked)
        // подпись затравки для «почему этот трек» — её исполнитель
        let byRef = Dictionary((liked + recent).map { ($0.ref, $0.mainArtistName) }, uniquingKeysWith: { first, _ in first })
        let choiceNames = Dictionary(chosen.map { ($0.track.ref, $0.artist.name) }, uniquingKeysWith: { first, _ in first })
        let answeredSeeds = zip(seeds, similar).compactMap { ref, list in list.map { _ in choiceNames[ref] ?? byRef[ref] ?? "" } }
        let split = HomeMath.split(similar: similar.compactMap { $0 }, tops: tops.compactMap { $0 }.map { $0.filter { ArtistPrefs.level(prefs, track: $0) != .never } },
                                   taste: history.taste(liked: liked), exclude: exclude, seedLabels: answeredSeeds)
        var fresh = HomeMath.freshReleases(albums.compactMap { $0 }.flatMap { $0.prefix(8) }, now: now())
        if fresh.count < 4, let more = try? await source.newReleases(limit: 16) {
            fresh = HomeMath.mergeReleases(fresh, more)
        }
        guard current() else { return }
        var next = Snapshot(forYou: split.forYou, discoveries: split.discoveries, releases: fresh, reasons: split.reasons, at: now())
        next.version = HomeMath.rulesVersion
        if let startKey, !chosen.isEmpty {
            starterSnapshot = (startKey, next)
        } else {
            starterSnapshot = nil
            snapshot = next
            save()
        }
    }

    /// «deadwilliam, gothviolence, lil peep…» — первые 3 уникальных артиста ряда.
    func subtitle(_ tracks: [Track]) -> String {
        HomeMath.subtitle(tracks)
    }

    private func save() {
        guard let loaded, loaded == scope, let file = loaded.file else { return }
        snapshot.correction = loaded.version
        guard let data = try? JSONEncoder().encode(snapshot) else { return }
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? data.write(to: file, options: .atomic)
    }
}

/// Чистая часть Главной — тесты гоняют на Linux.
enum HomeMath {
    /// Сколько треков в подборке («Для вас», «Открытия») — её страница, а не только полка Главной.
    static let rowLimit = 50
    /// Меньше стольких — подборка добирается ступенями послабления (просьба владельца 2026-11-30: «минимум 30»).
    static let minFill = 30
    /// Версия правил подборок: сменилась — снимок с диска освежается при первом открытии (2 — добор до `minFill`).
    static let rulesVersion = 2
    /// Сколько запросов к сервисам разом при сборке Главной.
    static let parallel = 6
    /// Сколько релизов в полке «Релизы».
    static let releaseLimit = 20
    /// Затравок из Любимых и из истории, похожих на затравку, артистов для популярного и треков у каждого.
    static let likedSeeds = 8
    static let recentSeeds = 4
    static let similarPerSeed = 30
    static let topArtists = 8
    static let topPerArtist = 20
    /// Свежий релиз — не старше стольких дней.
    static let releaseDays = 90
    /// Незнакомые артисты SoundCloud с меньшим числом прослушиваний — случайные заливы, не «Открытия».
    static let minPlaysUnknown = 1000

    /// Сиды подборок: `likedSeeds` случайных из 40 свежих Любимых и `recentSeeds` последних из истории, без повторов.
    static func seeds(liked: [Track], recent: [Track], random: () -> Double) -> [String] {
        var out = WaveMath.sample(Array(liked.prefix(40).map(\.ref)), likedSeeds, random: random)
        let total = out.count + recentSeeds
        for track in recent where out.count < total && !out.contains(track.ref) {
            out.append(track.ref)
        }
        return out
    }

    /// Списки по кругу: первый из каждого, второй из каждого…
    static func interleave(_ lists: [[Track]]) -> [Track] {
        let longest = lists.map(\.count).max() ?? 0
        var out: [Track] = []
        for i in 0 ..< longest {
            for list in lists where i < list.count { out.append(list[i]) }
        }
        return out
    }

    /// Похожее и популярное → «Для вас» и «Открытия». Без exclude, недоступных и повторов, не два трека
    /// одного артиста подряд. Каждая подборка набирается ступенями: строгая выборка, и если в ней меньше
    /// `minFill` — следующая ступень, мягче (до 2026-11-30 добора не было, и выходило 1–3 трека):
    /// - «Открытия» (незнакомые артисты): советуют ≥ 2 затравки и ≥ 1000 прослушиваний, по треку на артиста →
    ///   хватит и одной затравки → не хвост (≥ `minPlaysTail` или Яндекс без счётчика), до 2 треков артиста;
    /// - «Для вас»: знакомые артисты и их популярное, до 2 треков артиста → до 4 → незнакомое, что не ушло
    ///   в «Открытия», до 2 треков артиста.
    /// `reasons` — ref «Открытия» → подписи затравок (`seedLabels`, по индексу списка `similar`).
    static func split(similar: [[Track]], tops: [[Track]], taste: Taste, exclude: Set<String>,
                      seedLabels: [String] = [], limit: Int = rowLimit,
                      minimum: Int = minFill) -> (forYou: [Track], discoveries: [Track], reasons: [String: [String]]) {
        let pool = interleave(similar)
        // какие затравки (по индексу) советуют исполнителя
        var support: [String: Set<Int>] = [:]
        for (i, list) in similar.enumerated() {
            for track in list { for key in track.artistKeys where !key.isEmpty { support[key, default: []].insert(i) } }
        }
        func seedsOf(_ track: Track) -> [Int] {
            Array(track.artistKeys.reduce(into: Set<Int>()) { $0.formUnion(support[$1] ?? []) }).sorted()
        }
        func notTail(_ track: Track) -> Bool { (track.plays ?? Int.max) >= minPlaysTail }
        let known = pool.filter { taste.isKnown($0) }
        let unknown = pool.filter { !taste.isKnown($0) }
        let popular = unknown.filter { ($0.plays ?? Int.max) >= minPlaysUnknown }
        var seen = exclude
        // ступени: пока набрано меньше `minimum`, берём из следующей; лимит на артиста — общий для всех ступеней
        func fill(_ stages: [(list: [Track], cap: Int)]) -> [Track] {
            var counts: [String: Int] = [:]
            var out: [Track] = []
            for stage in stages where out.count < minimum {
                var pending: [Track] = []
                for track in stage.list where track.available && !seen.contains(track.ref) {
                    seen.insert(track.ref)
                    pending.append(track)
                    while out.count < limit, let i = pending.firstIndex(where: { t in
                        (counts[t.artistKey] ?? 0) < stage.cap && out.last?.artistKey != t.artistKey
                    }) {
                        let t = pending.remove(at: i)
                        counts[t.artistKey, default: 0] += 1
                        out.append(t)
                    }
                }
                // что не встало, снова доступно следующей ступени и другой подборке
                for track in pending { seen.remove(track.ref) }
            }
            return out
        }
        let discoveries = fill([
            (list: popular.filter { seedsOf($0).count >= 2 }, cap: 1),
            (list: popular, cap: 1),
            (list: unknown.filter(notTail), cap: 2),
        ])
        let familiar = interleave([known, interleave(tops)])
        let forYou = fill([
            (list: familiar, cap: 2),
            (list: familiar, cap: 4),
            (list: unknown.filter(notTail), cap: 2),
        ])
        var reasons: [String: [String]] = [:]
        for track in discoveries {
            var labelsSeen = Set<String>()
            let labels = seedsOf(track).compactMap { $0 < seedLabels.count ? seedLabels[$0] : nil }
                .filter { !$0.isEmpty && labelsSeen.insert($0.lowercased()).inserted }
            if !labels.isEmpty { reasons[track.ref] = labels }
        }
        return (forYou, discoveries, reasons)
    }

    /// Перезалив: то же название и длина в пределах этого — один трек разными аккаунтами.
    static let reuploadMs = 2000
    /// Ниже этой доли медианы прослушиваний выдачи (и ниже `minPlaysTail`) — хвост, а не похожее.
    static let tailMedianShare = 0.01
    static let minPlaysTail = 100

    /// Выдача похожего без хвоста (порт ПК `cleanSimilar(pool, 0)`): склеивает перезаливы (то же название
    /// без регистра и длина ±2 с) и выкидывает почти не слушанное — порог 1 % медианы, не меньше 100, но не
    /// выше самой медианы (нишевая выдача целиком остаётся). Треки без счётчика (Яндекс) не трогает.
    static func cleanPool(_ tracks: [Track]) -> [Track] {
        var kept: [Track] = []
        for track in tracks {
            let title = track.title.lowercased()
            let dup = track.durationMs > 0 && kept.contains {
                $0.durationMs > 0 && $0.title.lowercased() == title && abs($0.durationMs - track.durationMs) <= reuploadMs
            }
            if !dup { kept.append(track) }
        }
        let counted = kept.compactMap(\.plays).sorted()
        guard !counted.isEmpty else { return kept }
        let m = counted.count / 2
        let median = counted.count % 2 == 1 ? Double(counted[m]) : Double(counted[m - 1] + counted[m]) / 2
        let floor = min(median, max(Double(minPlaysTail), median * tailMedianShare))
        return kept.filter { track in
            guard let plays = track.plays else { return true }
            return Double(plays) >= floor
        }
    }

    /// Ключ сортировки релиза: `YYYY-MM-DD`, без даты — `YYYY-00-00`.
    static func releaseKey(_ album: Album) -> String {
        album.released ?? String(format: "%04d-00-00", album.year ?? 0)
    }

    static func dayString(_ date: Date) -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(identifier: "UTC")!
        let c = calendar.dateComponents([.year, .month, .day], from: date)
        return String(format: "%04d-%02d-%02d", c.year ?? 0, c.month ?? 0, c.day ?? 0)
    }

    /// Свежие релизы: вышли за последние 90 дней (не в будущем), без точной даты — в этом году;
    /// без повторов (по ref и по «артист + название»), новые первыми, до 20.
    static func freshReleases(_ albums: [Album], now: Date, days: Int = releaseDays, limit: Int = releaseLimit) -> [Album] {
        let today = dayString(now)
        let cutoff = dayString(now.addingTimeInterval(-Double(days) * 86_400))
        let year = Int(today.prefix(4)) ?? 0
        let fresh = albums.filter { album in
            if let released = album.released { return released >= cutoff && released <= today }
            return album.year == year
        }
        return mergeReleases(fresh.sorted { releaseKey($0) > releaseKey($1) }, [], limit: limit)
    }

    /// Склеить два списка релизов без повторов, порядок сохраняется.
    static func mergeReleases(_ first: [Album], _ second: [Album], limit: Int = releaseLimit) -> [Album] {
        var refs = Set<String>()
        var names = Set<String>()
        var out: [Album] = []
        for album in first + second where out.count < limit {
            let name = "\(album.artist.lowercased())\u{1F}\(album.title.lowercased())"
            guard refs.insert(album.ref).inserted, names.insert(name).inserted else { continue }
            out.append(album)
        }
        return out
    }

    /// «deadwilliam, gothviolence, lil peep…»: первые 3 уникальных артиста (без учёта регистра),
    /// «…» — если артистов больше.
    static func subtitle(_ tracks: [Track], count: Int = 3) -> String {
        var keys = Set<String>()
        var names: [String] = []
        var more = false
        for track in tracks {
            let name = track.mainArtistName.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !name.isEmpty, keys.insert(name.lowercased()).inserted else { continue }
            if names.count == count {
                more = true
                break
            }
            names.append(name)
        }
        return names.joined(separator: ", ") + (more ? "…" : "")
    }
}
