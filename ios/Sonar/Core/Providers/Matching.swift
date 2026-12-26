import Foundation

/// Тот же трек на другом сервисе: трек SoundCloud → Яндекс Музыка, чтобы играть его в FLAC / 320 (без Go+
/// SoundCloud отдаёт максимум AAC 160). Правила строгие — лучше сыграть SoundCloud, чем чужую версию:
/// длительность ±3 с, исполнитель совпадает, название почти одинаковое (≥ 0.9), а «версии» (remix, live,
/// sped up, slowed…) совпадают с обеих сторон. Порт `providers/matching.rs`; зеркало на Android — `Matching.kt`. Та же сверка ищет трек
/// в резервном сервисе (`Fallback.swift`): тот же трек на любом сервисе, не только на Яндексе.
struct TrackMatch: Sendable {
    static let maxDurationDiffMs = 3000
    static let minTitle = 0.9

    /// Исполнители-кандидаты: из «АРТИСТ - ТРЕК», из метаданных, залившего, фиты.
    var artists: [String]
    var titles: [String]
    var durationMs: Int
    /// Слова «версий» исходного названия — у найденного должны быть те же.
    let versions: Set<String>

    static let versionWords: Set<String> = [
        "remix", "rmx", "live", "acoustic", "sped", "speed", "slowed", "reverb", "nightcore", "instrumental", "karaoke",
        "clean", "explicit", "cover", "edit", "mix", "version", "demo", "remaster", "remastered",
        "ремастер", "концерт", "ремикс", "лайв", "акустика", "акустическая",
    ]
    static let word = Pattern(#"[\p{L}\p{N}]+"#)
    static let artistSplit = Pattern(#"(?i)\s*,\s*|\s+(?:&|feat\.?|ft\.?|x|\+|×|и|and|with|w/)\s+"#)

    // Общая пометка без года не разделяет дубли. Уточнение версии сохраняем.
    private static let bareRemaster = Pattern(#"[(\[]\s*remaster(?:ed)?\s*[)\]]"#)

    static func versions(_ s: String) -> Set<String> {
        let lower = s.lowercased()
        let title = lower.contains("remaster") ? bareRemaster.replaceAll(lower, with: " ") : lower
        // До очистки названия: keywordTitle убирает скобки вместе с пометкой версии.
        let tokens = word.findAll(title)
        var result = Set<String>()
        for (i, token) in tokens.enumerated() {
            switch token {
            case "spedup": result.insert("sped")
            case "speedup": result.insert("speed")
            case "radioedit": result.formUnion(["edit", "radioedit"])
            case "edit":
                result.insert("edit")
                if i > 0, tokens[i - 1] == "radio" { result.insert("radioedit") }
            default:
                if versionWords.contains(token) { result.insert(token) }
            }
        }
        return result
    }

    private static func recordingTitle(_ title: String) -> String {
        let clean = TrackText.cleanTitle(title)
        if clean != title, versions(clean) != versions(title) {
            return title.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        return clean
    }

    static func artistNames(_ s: String) -> [String] {
        artistSplit.split(s).map(TrackText.norm).filter { !$0.isEmpty }
    }

    /// uploader — ник залившего на SoundCloud, metaArtist — `publisher_metadata.artist`.
    static func soundCloud(uploader: String, metaArtist: String?, title: String, durationMs: Int) -> TrackMatch {
        var artists: [String] = []
        var titles: [String] = []
        let named = [metaArtist ?? "", uploader].map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
        // перезалив «АРТИСТ - ТРЕК»: первый вариант разбора (docs/TITLE_SPLIT.md)
        if let reupload = TitleSplit.reuploadVariants(artist: named.first ?? "", title: title).first {
            artists.append(reupload.artist)
            titles.append(Self.recordingTitle(reupload.title))
        }
        for artist in named where !artists.contains(artist) {
            artists.append(artist)
        }
        let keyword = TrackText.keywordTitle(title)
        let markers = versions(title)
        let forms = [recordingTitle(title)] + (markers.isEmpty ? [keyword.core] : [])
        for candidate in forms where !candidate.isEmpty && !titles.contains(candidate) {
            titles.append(candidate)
        }
        artists.append(contentsOf: keyword.feats)
        return TrackMatch(artists: artists, titles: titles, durationMs: durationMs, versions: markers)
    }

    /// Запросы к поиску Яндекса по порядку.
    var queries: [String] {
        var out: [String] = []
        for artist in artists.prefix(2) {
            if let title = titles.first {
                let query = "\(TrackText.firstArtist(artist)) \(title)"
                if !out.contains(query) { out.append(query) }
            }
        }
        return out
    }

    /// Трек Sonar → что искать на другом сервисе: SoundCloud — как `soundCloud(…)` (залил — исполнитель,
    /// «АРТИСТ - ТРЕК» в названии), Яндекс — его артисты и название.
    static func from(_ track: Track) -> TrackMatch {
        if track.service == .soundcloud {
            return soundCloud(uploader: track.artist, metaArtist: nil, title: track.title, durationMs: track.durationMs)
        }
        var artists = track.artists.map(\.name).filter { !$0.trimmingCharacters(in: .whitespaces).isEmpty }
        if artists.isEmpty { artists = [track.artist] }
        var titles: [String] = []
        let keyword = TrackText.keywordTitle(track.title)
        let markers = versions(track.title)
        let forms = [recordingTitle(track.title)] + (markers.isEmpty ? [keyword.core] : [])
        for candidate in forms where !candidate.isEmpty && !titles.contains(candidate) {
            titles.append(candidate)
        }
        return TrackMatch(artists: artists, titles: titles, durationMs: track.durationMs, versions: markers)
    }

    /// Лучший кандидат из выдачи или nil.
    func best(_ candidates: [Track]) -> Track? {
        best(candidates, reuploads: false)
    }

    /// reuploads — кандидаты с SoundCloud: у них настоящий артист часто в названии «АРТИСТ - ТРЕК».
    /// Недоступные (`available == false`) не берём: их и заменяем.
    func best(_ candidates: [Track], reuploads: Bool) -> Track? {
        var best: (track: Track, score: Double)?
        for candidate in candidates where candidate.available {
            if let score = score(candidate, reuploads: reuploads), best.map({ score > $0.score }) ?? true {
                best = (candidate, score)
            }
        }
        return best?.track
    }

    /// Похожесть названия (0.9…1.0), если кандидат — тот же трек; иначе nil. Доступность не смотрит —
    /// это общая сверка для резерва (этап 4), импорта по ссылке (этап 5) и дублей (этап 7).
    func score(_ candidate: Track, reuploads: Bool = false) -> Double? {
        if durationMs > 0, candidate.durationMs > 0, abs(durationMs - candidate.durationMs) > Self.maxDurationDiffMs { return nil }
        var names = candidate.artists.map { TrackText.norm($0.name) } + Self.artistNames(candidate.artist)
        var foundTitles = [TrackText.norm(Self.recordingTitle(candidate.title))]
        if reuploads, let reupload = TitleSplit.reuploadVariants(artist: candidate.artist, title: candidate.title).first {
            names += Self.artistNames(reupload.artist)
            foundTitles.append(TrackText.norm(Self.recordingTitle(reupload.title)))
        }
        let wanted = Set(artists.flatMap(Self.artistNames))
        let theirs = Set(names.filter { !$0.isEmpty })
        guard !theirs.isDisjoint(with: wanted), Self.versions(candidate.title) == versions else { return nil }
        foundTitles.removeAll { $0.isEmpty }
        // Исполнитель ремикса и место концерта могут отличаться всего парой букв.
        // Если очистка сняла целиком блок версии, одного названия оригинала недостаточно.
        let strict = versions.intersection(["remix", "rmx", "ремикс", "live", "лайв"])
        if !versions.isEmpty {
            let exact = foundTitles.contains { found in
                strict.allSatisfy { found.contains($0) } && titles.contains { TrackText.norm($0) == found }
            }
            return exact ? 1 : nil
        }
        let score = titles.flatMap { title in foundTitles.map { TrackText.similarity(TrackText.norm(title), $0) } }.max() ?? 0
        return score >= Self.minTitle ? score : nil
    }

    /// Один ли это трек (по метаданным, без сети) — в обе стороны: перезалив «АРТИСТ - ТРЕК» с SoundCloud
    /// совпадает с треком Яндекса и наоборот. Порт `same_track` из `providers/matching.rs`.
    static func sameTrack(_ a: Track, _ b: Track) -> Bool {
        a.ref == b.ref
            || from(a).score(b, reuploads: b.service == .soundcloud) != nil
            || from(b).score(a, reuploads: a.service == .soundcloud) != nil
    }
}
