import Foundation

// Android — core/offline/OfflineMix.kt, менять в обоих местах (только комментарий, код не менялся).
// «Sonar Mix офлайн» (`docs/OFFLINE.md` §6.1): микс только из того, что играет без сети. Порт ПК
// `windows/src/lib/offline-mix.ts` — **менять в обоих местах** (веса, пороги, порядок очков, тесты `OfflineMixTests` и
// `offline-mix.test.ts`). Никаких похожих из сервисов: порядок по своим сигналам (лайк, прослушивания, давность,
// пропуски, теги последних прослушиваний) плюс немного случайности, чтобы микс не был одним и тем же списком.
// Отличие: теги на ПК режет `wave.rs` `parse_tags` (склейка написаний), здесь — упрощённо (`OfflineMixTags`).

/// Что Sonar знает о треке (на ПК — `offline_mix_signals`, на iPhone — из `PlayHistory.signals`).
struct MixSignalLike: Sendable, Equatable {
    var ref: String
    var plays: Int
    /// Последнее прослушивание, мс; 0 — не слушали.
    var lastPlayed: Double
    var skips: Int
    var tags: [String]

    init(ref: String, plays: Int = 0, lastPlayed: Double = 0, skips: Int = 0, tags: [String] = []) {
        self.ref = ref
        self.plays = plays
        self.lastPlayed = lastPlayed
        self.skips = skips
        self.tags = tags
    }
}

struct MixInput: Sendable {
    var liked: Set<String> = []
    var signals: [MixSignalLike] = []
    /// Теги последних прослушиваний (с повторами — чем чаще, тем весомее).
    var recentTags: [String] = []
    /// «Сейчас», мс.
    var now: Double
}

/// Трек, который можно поставить в микс.
protocol MixCandidate: Sendable {
    var ref: String { get }
    var artist: String { get }
}

extension Track: MixCandidate {}

enum OfflineMix {
    /// Меньше — микс не предлагаем: на пяти треках «умная» волна — враньё.
    static let minPool = 20
    /// Сколько треков в одном миксе.
    static let length = 50

    private static let wLiked = 1.5
    private static let wPlays = 0.5
    private static let wRecency = 0.8
    private static let wJustPlayed = 1.0
    private static let wSkips = 1.5
    private static let wTags = 1.2
    private static let wJitter = 1.0
    private static let dayMs = 86_400_000.0
    /// За сколько дней бонус давности падает вдвое.
    private static let recencyHalfLifeDays = 14.0
    /// Только что игравшее в начало микса не ставим.
    private static let justPlayedMs = 2 * 3_600_000.0

    /// Доля тегов трека, которые звучали недавно (0…1).
    nonisolated static func tagAffinity(_ tags: [String], recent: Set<String>) -> Double {
        if tags.isEmpty || recent.isEmpty { return 0 }
        return Double(tags.filter { recent.contains($0) }.count) / Double(tags.count)
    }

    /// Очки трека без случайности: чем выше, тем раньше в миксе.
    nonisolated static func score(_ signal: MixSignalLike?, liked: Bool, recent: Set<String>, now: Double) -> Double {
        let likedBonus = liked ? wLiked : 0
        guard let signal else { return likedBonus }
        let plays = log1p(Double(signal.plays)) * wPlays
        let age = signal.lastPlayed > 0 ? now - signal.lastPlayed : Double.infinity
        let recency = age.isFinite ? wRecency * pow(0.5, age / dayMs / recencyHalfLifeDays) : 0
        let justPlayed = age < justPlayedMs ? wJustPlayed : 0
        let total = signal.plays + signal.skips
        let skipRatio = Double(signal.skips) / Double(total == 0 ? 1 : total)
        let tags = tagAffinity(signal.tags, recent: recent) * wTags
        return likedBonus + plays + recency - justPlayed - skipRatio * wSkips + tags
    }

    /// Тот же исполнитель два раза подряд — следующий другой подтягивается вперёд (порядок остальных тот же).
    nonisolated static func spreadArtists<T: MixCandidate>(_ tracks: [T]) -> [T] {
        var rest = tracks
        var out: [T] = []
        while !rest.isEmpty {
            let prev = out.last?.artist.lowercased()
            let i = rest.firstIndex { $0.artist.lowercased() != prev } ?? 0
            out.append(rest.remove(at: i))
        }
        return out
    }

    /// Микс из доступных треков: очки + случайность, сверху лучшие, исполнители вперемешку. `rand` — снаружи,
    /// чтобы тесты были повторяемыми (зовётся по разу на трек пула, в порядке пула).
    nonisolated static func rank<T: MixCandidate>(_ pool: [T], input: MixInput, rand: () -> Double) -> [T] {
        var byRef: [String: MixSignalLike] = [:]
        for s in input.signals { byRef[s.ref] = s }
        let recent = Set(input.recentTags)
        let scored = pool.enumerated().map { index, track in
            (index: index, track: track,
             score: score(byRef[track.ref], liked: input.liked.contains(track.ref), recent: recent, now: input.now)
                + rand() * wJitter)
        }
        // при равных очках — порядок пула (в JS сортировка стабильная, в Swift — не обещана)
        let top = scored.sorted { $0.score != $1.score ? $0.score > $1.score : $0.index < $1.index }.prefix(length)
        return spreadArtists(top.map { $0.track })
    }
}

/// Сигналы микса из истории телефона: `PlaySignal` (прослушан / пропущен) и «Недавнее» с тегами.
enum OfflineMixSignals {
    /// Теги скольких последних прослушиваний берём (на ПК `RECENT_PLAYS`).
    static let recentPlays = 50

    nonisolated static func build(refs: [String], signals: [PlaySignal], tracks: [Track], recent: [Track])
        -> (signals: [MixSignalLike], recentTags: [String]) {
        let wanted = Set(refs)
        var plays: [String: (count: Int, last: Double)] = [:]
        var skips: [String: Int] = [:]
        for s in signals where wanted.contains(s.ref) {
            switch s.kind {
            case .play:
                let ms = s.at.timeIntervalSince1970 * 1000
                let prev = plays[s.ref] ?? (0, 0)
                plays[s.ref] = (prev.count + 1, max(prev.last, ms))
            case .skip:
                skips[s.ref, default: 0] += 1
            case .finish:
                break // дослушал — это тот же play, второй раз не считаем
            }
        }
        var tagsByRef: [String: [String]] = [:]
        for track in tracks where wanted.contains(track.ref) {
            tagsByRef[track.ref] = OfflineMixTags.parse(track.tags ?? "", own: track.artistKeys)
        }
        let out = refs.map { ref in
            MixSignalLike(ref: ref, plays: plays[ref]?.count ?? 0, lastPlayed: plays[ref]?.last ?? 0,
                          skips: skips[ref] ?? 0, tags: tagsByRef[ref] ?? [])
        }
        let recentTags = recent.prefix(recentPlays).flatMap { OfflineMixTags.parse($0.tags ?? "", own: $0.artistKeys) }
        return (out, recentTags)
    }
}

/// Упрощённый разбор строки жанра и тегов (`Track.tags`): нижний регистр, разделители `, ; / & # "` и пробелы,
/// «hip-hop» → «hiphop», без коротких слов, чисел и имени своего артиста, не больше восьми. Полный `parse_tags` ПК
/// (фразы в кавычках, склейка написаний, годы) на телефоне не нужен: это только «похоже ли на то, что слушал».
enum OfflineMixTags {
    static let maxTags = 8

    nonisolated static func parse(_ raw: String, own: [String]) -> [String] {
        let separators = CharacterSet(charactersIn: ",;/&#\"").union(.whitespacesAndNewlines)
        var out: [String] = []
        for part in raw.lowercased().replacingOccurrences(of: "-", with: "").components(separatedBy: separators) {
            guard part.count >= 3, !part.allSatisfy(\.isNumber), !own.contains(part), !out.contains(part) else { continue }
            out.append(part)
            if out.count == maxTags { break }
        }
        return out
    }
}
