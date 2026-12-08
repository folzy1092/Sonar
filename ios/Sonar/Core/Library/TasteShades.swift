import Foundation

// Android — core/library/TasteShades.kt, менять во всех местах (ПК, iPhone, Android).

/// «Вкус» сам из статистики (docs/TASTE_AUTO.md) — порт ПК `windows/src/lib/taste-shades.ts`, **правила менять в обоих
/// местах** (тесты — `TasteShadesTests.swift` и `taste-shades.test.ts`, одни и те же примеры). Оттенок — группа связанных
/// артистов из твоей музыки за 90 дней; уровень оттенка пишется каждому его артисту в `wave.artist_prefs`.
/// Отличие от ПК — только источник связей: у телефона нет карты исполнителей, связи — общие треки (feat.) из
/// прослушиваний и Любимых (`TasteSources.build`).

/// Артист из статистики за окно; ключ — как в `wave.artist_prefs` (`ArtistPrefs.key`).
struct ShadeArtist: Equatable, Sendable {
    var key: String
    var name: String
    /// Засчитанные прослушивания за 90 дней (совместный трек — каждому соавтору).
    var plays: Int
    /// Из них за 14 дней.
    var recent: Int = 0
    var liked: Int = 0
    /// Ранних пропусков (сигнал волны) за 90 дней.
    var skips: Int = 0
    /// Обложки его треков, самые слушаемые первыми.
    var covers: [String] = []
}

struct ShadeEdge: Equatable, Sendable {
    var a: String
    var b: String
    var w: Double
}

/// «Средне» — уровня нет.
enum ShadeLevel: String, CaseIterable, Sendable {
    case more, mid, less, never

    var title: String {
        switch self {
        case .more: "вкус::Чаще"
        case .mid: "вкус::Средне"
        case .less: "вкус::Реже"
        case .never: "вкус::Нет"
        }
    }

    var artistLevel: ArtistLevel? {
        switch self {
        case .more: .more
        case .mid: nil
        case .less: .less
        case .never: .never
        }
    }
}

struct Shade: Equatable, Sendable, Identifiable {
    var id: String
    var keys: [String]
    var names: [String]
    var more: Int
    /// Доля, целые проценты.
    var share: Int
    var plays: Int
    var covers: [String]
    var level: ShadeLevel?
}

struct TasteView: Equatable, Sendable {
    var shades: [Shade]
    var rest: (share: Int, count: Int)?
    var total: Int

    static func == (l: TasteView, r: TasteView) -> Bool {
        l.shades == r.shades && l.total == r.total && l.rest?.share == r.rest?.share && l.rest?.count == r.rest?.count
    }
}

enum TasteHintKind: String, Sendable {
    case listening, around, skips
}

struct TasteHint: Equatable, Sendable, Identifiable {
    var id: String
    var kind: TasteHintKind
    var key: String
    var name: String
    var from: String?
    var level: ArtistLevel
}

struct AroundCandidate: Equatable, Sendable {
    var name: String
    var from: String
}

enum TasteShades {
    static let maxShades = 12
    static let minShare = 0.01
    static let minPlays = 10
    static let hintsMax = 3
    static let hintHideMs: Int64 = 30 * 86_400_000
    static let hintRecent = 3
    static let hintSkips = 3
    static let releaseMinShare = 2
    private static let labelRounds = 10
    private static let eps = 1e-9

    /// Порядок: прослушивания, лайки, ключ — как на ПК.
    static func before(_ a: ShadeArtist, _ b: ShadeArtist) -> Bool {
        if a.plays != b.plays { return a.plays > b.plays }
        if a.liked != b.liked { return a.liked > b.liked }
        return a.key < b.key
    }

    /// Группы артистов распространением меток по связям; без связей — своя группа. Сначала самые слушаемые.
    static func groups(_ artists: [ShadeArtist], _ edges: [ShadeEdge]) -> [[String]] {
        let order = artists.sorted(by: before)
        var label: [String: Int] = [:]
        for (i, a) in order.enumerated() { label[a.key] = i }
        var adj: [String: [String: Double]] = [:]
        // порядок соседей важен для равных весов — держим порядок появления, как Map в TS
        var adjOrder: [String: [String]] = [:]
        for e in edges where e.a != e.b && label[e.a] != nil && label[e.b] != nil && e.w > 0 {
            for (x, y) in [(e.a, e.b), (e.b, e.a)] {
                if adj[x]?[y] == nil { adjOrder[x, default: []].append(y) }
                adj[x, default: [:]][y, default: 0] += e.w
            }
        }
        for _ in 0 ..< labelRounds {
            var moved = false
            for a in order {
                guard let nb = adj[a.key], !nb.isEmpty else { continue }
                var score: [Int: Double] = [:]
                var scoreOrder: [Int] = []
                for k in adjOrder[a.key] ?? [] {
                    let l = label[k]!
                    if score[l] == nil { scoreOrder.append(l) }
                    score[l, default: 0] += nb[k]!
                }
                var best = label[a.key]!
                var bestScore = score[best] ?? 0
                for l in scoreOrder {
                    let s = score[l]!
                    if s > bestScore + eps || (abs(s - bestScore) <= eps && l < best) {
                        best = l
                        bestScore = s
                    }
                }
                if best != label[a.key] {
                    label[a.key] = best
                    moved = true
                }
            }
            if !moved { break }
        }
        var out: [[String]] = []
        var index: [Int: Int] = [:]
        for (i, a) in order.enumerated() {
            let l = (adj[a.key]?.isEmpty == false) ? label[a.key]! : -1 - i
            if let at = index[l] {
                out[at].append(a.key)
            } else {
                index[l] = out.count
                out.append([a.key])
            }
        }
        return out
    }

    /// Коллаж: первая обложка каждого, потом вторые… — до 4, без повторов.
    static func covers(_ members: [ShadeArtist], max: Int = 4) -> [String] {
        var out: [String] = []
        let depth = members.map(\.covers.count).max() ?? 0
        var i = 0
        while i < depth, out.count < max {
            for m in members where i < m.covers.count {
                let c = m.covers[i]
                if !c.isEmpty, !out.contains(c) { out.append(c) }
                if out.count >= max { break }
            }
            i += 1
        }
        return out
    }

    /// Уровень строгого большинства («Средне» — без уровня), иначе nil.
    static func level(_ keys: [String], prefs: [String: ArtistPref]) -> ShadeLevel? {
        guard !keys.isEmpty else { return nil }
        var count: [ShadeLevel: Int] = [:]
        for k in keys {
            let l: ShadeLevel = switch prefs[k]?.level {
            case .more?: .more
            case .less?: .less
            case .never?: .never
            case nil: .mid
            }
            count[l, default: 0] += 1
        }
        for l in ShadeLevel.allCases where (count[l] ?? 0) * 2 > keys.count { return l }
        return nil
    }

    static func view(_ artists: [ShadeArtist], _ edges: [ShadeEdge], prefs: [String: ArtistPref]) -> TasteView {
        let pool = artists.filter { !$0.key.isEmpty && ($0.plays > 0 || $0.liked > 0) }
        let byKey = Dictionary(pool.map { ($0.key, $0) }, uniquingKeysWith: { a, _ in a })
        let total = pool.reduce(0) { $0 + $1.plays }
        guard total > 0 else { return TasteView(shades: [], rest: nil, total: 0) }
        var gs = groups(pool, edges).map { keys -> (members: [ShadeArtist], plays: Int) in
            let members = keys.compactMap { byKey[$0] }.sorted(by: before)
            return (members, members.reduce(0) { $0 + $1.plays })
        }
        gs.sort { $0.plays != $1.plays ? $0.plays > $1.plays : $0.members[0].key < $1.members[0].key }
        var shades: [Shade] = []
        var restPlays = 0
        var restCount = 0
        for g in gs {
            if shades.count >= maxShades || Double(g.plays) / Double(total) < minShare {
                restPlays += g.plays
                restCount += g.members.count
                continue
            }
            let keys = g.members.map(\.key)
            let named = g.members.count <= 3 ? g.members.count : 2
            shades.append(Shade(id: "shade:\(keys[0])", keys: keys, names: g.members.prefix(named).map(\.name),
                                more: g.members.count - named, share: percent(g.plays, total), plays: g.plays,
                                covers: covers(g.members), level: level(keys, prefs: prefs)))
        }
        return TasteView(shades: shades, rest: restCount > 0 ? (percent(restPlays, total), restCount) : nil, total: total)
    }

    /// `Math.round` из JS: половина — вверх.
    static func percent(_ part: Int, _ total: Int) -> Int {
        Int((100 * Double(part) / Double(total) + 0.5).rounded(.down))
    }

    static func with(_ prefs: [String: ArtistPref], names: [String], level: ShadeLevel) -> [String: ArtistPref] {
        names.reduce(prefs) { ArtistPrefs.with($0, name: $1, level: level.artistLevel) }
    }

    // MARK: подсказки

    static func hints(_ artists: [ShadeArtist], prefs: [String: ArtistPref], around: [AroundCandidate],
                      hidden: [String: Int64], now: Int64) -> [TasteHint] {
        let shown = { (id: String) in hidden[id].map { now - $0 >= hintHideMs } ?? true }
        let free = { (key: String) in prefs[key] == nil }
        let byKey = Dictionary(artists.map { ($0.key, $0) }, uniquingKeysWith: { a, _ in a })
        let listening = artists.filter { $0.recent >= hintRecent && free($0.key) }
            .sorted { $0.recent != $1.recent ? $0.recent > $1.recent : before($0, $1) }
            .map { TasteHint(id: "listening:\($0.key)", kind: .listening, key: $0.key, name: $0.name, level: .more) }
        let near = around.map { ($0, ArtistPrefs.key($0.name)) }
            .filter { !$0.1.isEmpty && free($0.1) && (byKey[$0.1]?.plays ?? 0) <= 1 }
            .map { TasteHint(id: "around:\($0.1)", kind: .around, key: $0.1, name: $0.0.name, from: $0.0.from, level: .more) }
        let skips = artists.filter { $0.skips >= hintSkips && $0.skips >= $0.plays && prefs[$0.key]?.level != .less && prefs[$0.key]?.level != .never }
            .sorted { $0.skips != $1.skips ? $0.skips > $1.skips : before($0, $1) }
            .map { TasteHint(id: "skips:\($0.key)", kind: .skips, key: $0.key, name: $0.name, level: .less) }
        let lists = [listening, near, skips].map { $0.filter { shown($0.id) } }
        var out: [TasteHint] = []
        var seen = Set<String>()
        var i = 0
        while out.count < hintsMax, lists.contains(where: { i < $0.count }) {
            for l in lists where i < l.count && out.count < hintsMax {
                if seen.insert(l[i].key).inserted { out.append(l[i]) }
            }
            i += 1
        }
        return out
    }

    static func hide(_ hidden: [String: Int64], id: String, now: Int64) -> [String: Int64] {
        var out = hidden.filter { now - $0.value < hintHideMs }
        out[id] = now
        return out
    }

    // MARK: новинки

    /// Ссылки исполнителей для ленты новинок (ПК `store/taste.rs` `release_artist_refs_for`): подписки, кроме «Реже» /
    /// «Никогда», потом артисты из `allow` по трекам (`tracks` — сначала самые слушаемые), по одной ссылке на артиста.
    static func releaseRefs(saved: [(ref: String, name: String)], tracks: [Track], allow: Set<String>, block: Set<String>,
                            limit: Int) -> [String] {
        var out: [String] = []
        var keys = Set<String>()
        for a in saved {
            let k = ArtistPrefs.key(a.name)
            if !block.contains(k), !out.contains(a.ref) {
                keys.insert(k)
                out.append(a.ref)
            }
        }
        for track in tracks {
            for a in track.artists {
                let k = ArtistPrefs.key(a.name)
                guard allow.contains(k), !block.contains(k), !keys.contains(k), a.ref.contains(":") else { continue }
                keys.insert(k)
                out.append(a.ref)
            }
            if out.count >= limit { break }
        }
        return Array(out.prefix(limit))
    }

    /// Подписки + артисты оттенков с долей ≥ 2 % + «Чаще»; «Реже» и «Никогда» — никогда.
    static func releaseKeys(_ view: TasteView, prefs: [String: ArtistPref], follows: [String]) -> Set<String> {
        var out = Set(follows.map(ArtistPrefs.key))
        for s in view.shades where s.share >= releaseMinShare { out.formUnion(s.keys) }
        for (k, p) in prefs where p.level == .more { out.insert(k) }
        for (k, p) in prefs where p.level == .less || p.level == .never { out.remove(k) }
        out.remove("")
        return out
    }
}

/// Сырьё оттенков из журнала iPhone: прослушивания (`PlayLog`), Любимые, пропуски волны (`PlaySignal.skip` с весом 1 —
/// ранний пропуск, как −1 у `wave::reward`), связи соавторов — общие треки.
enum TasteSources {
    static let windowDays = 90.0
    static let recentDays = 14.0

    static func build(rows: [PlayRow], tracks: [String: Track], liked: [Track], signals: [PlaySignal], now: Date)
        -> (artists: [ShadeArtist], edges: [ShadeEdge]) {
        let since = now.addingTimeInterval(-windowDays * 86_400)
        let recentSince = now.addingTimeInterval(-recentDays * 86_400)
        var acc: [String: ShadeArtist] = [:]
        var coverCount: [String: [String: Int]] = [:]
        var pairs: [String: Set<String>] = [:]

        func names(_ track: Track?, fallback: String) -> [String] {
            var out: [String] = []
            for a in track?.artists ?? [] {
                let n = a.name.trimmingCharacters(in: .whitespacesAndNewlines)
                if !n.isEmpty, !out.contains(where: { $0.lowercased() == n.lowercased() }) { out.append(n) }
            }
            if out.isEmpty {
                let n = (track?.artist ?? fallback).trimmingCharacters(in: .whitespacesAndNewlines)
                if !n.isEmpty { out.append(n) }
            }
            return out
        }

        func touch(_ list: [String], cover: String?, ref: String, _ f: (inout ShadeArtist) -> Void) {
            let keys = list.map(ArtistPrefs.key)
            for (n, k) in zip(list, keys) {
                var a = acc[k] ?? ShadeArtist(key: k, name: n, plays: 0)
                f(&a)
                acc[k] = a
                if let cover, !cover.isEmpty { coverCount[k, default: [:]][cover, default: 0] += 1 }
            }
            for i in 0 ..< keys.count {
                for j in (i + 1) ..< keys.count {
                    let (x, y) = keys[i] < keys[j] ? (keys[i], keys[j]) : (keys[j], keys[i])
                    pairs["\(x)\u{0}\(y)", default: []].insert(ref)
                }
            }
        }

        for row in rows where row.at >= since {
            let track = tracks[row.ref]
            let fresh = row.at >= recentSince
            touch(names(track, fallback: row.artist), cover: track?.coverURL, ref: row.ref) {
                $0.plays += 1
                if fresh { $0.recent += 1 }
            }
        }
        for track in liked {
            touch(names(track, fallback: track.artist), cover: track.coverURL, ref: track.ref) { $0.liked += 1 }
        }
        for s in signals where s.kind == .skip && s.weight >= 1 && s.at >= since {
            guard let key = s.artists.first.map(ArtistPrefs.key), !key.isEmpty else { continue }
            // в сигнале — ключи (нижний регистр); имя как на экране — из карточки трека, если она есть
            let shown = names(tracks[s.ref], fallback: "").first { ArtistPrefs.key($0) == key } ?? key
            var a = acc[key] ?? ShadeArtist(key: key, name: shown, plays: 0)
            a.skips += 1
            acc[key] = a
        }
        let artists = acc.values.map { a -> ShadeArtist in
            var a = a
            a.covers = (coverCount[a.key] ?? [:]).sorted { $0.value != $1.value ? $0.value > $1.value : $0.key < $1.key }
                .prefix(4).map(\.key)
            return a
        }.sorted { $0.plays != $1.plays ? $0.plays > $1.plays : $0.key < $1.key }
        let edges = pairs.map { pair, refs -> ShadeEdge in
            let parts = pair.split(separator: "\u{0}", maxSplits: 1).map(String.init)
            return ShadeEdge(a: parts[0], b: parts.count > 1 ? parts[1] : "", w: Double(refs.count))
        }.sorted { $0.a != $1.a ? $0.a < $1.a : $0.b < $1.b }
        return (artists, edges)
    }
}
