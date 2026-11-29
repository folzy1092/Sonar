import Foundation

/// Трек исполнителя для «Все треки» (IOS_COMPACT Э6, порт `ArtistTrack` ПК): трек и дата выхода `YYYY-MM-DD`.
struct ArtistTrack: Hashable, Sendable {
    var track: Track
    var released: String?
}

/// Сортировка «Все треки» — как на ПК (`ArtistPage.svelte`): популярные · новые · название · длительность.
enum ArtistTrackSort: String, CaseIterable, Sendable {
    case popular, newest, title, duration

    var label: String {
        switch self {
        case .popular: "Популярные"
        case .newest: "Новые"
        case .title: "Название"
        case .duration: "Длительность"
        }
    }

    /// Упорядочить; при равенстве — исходный порядок сервиса (у Яндекса он и есть «по популярности»).
    func apply(_ list: [ArtistTrack]) -> [ArtistTrack] {
        let indexed = Array(list.enumerated())
        let sorted = indexed.sorted { a, b in
            switch self {
            case .popular:
                let pa = a.element.track.plays ?? -1, pb = b.element.track.plays ?? -1
                if pa != pb { return pa > pb }
            case .newest:
                let ra = a.element.released ?? "", rb = b.element.released ?? ""
                if ra != rb { return ra > rb }
            case .title:
                let order = a.element.track.title.localizedStandardCompare(b.element.track.title)
                if order != .orderedSame { return order == .orderedAscending }
            case .duration:
                let da = a.element.track.durationMs, db = b.element.track.durationMs
                if da != db { return da > db }
            }
            return a.offset < b.offset
        }
        return sorted.map(\.element)
    }
}

/// «Похожие» у исполнителя (IOS_COMPACT Э6, В7): сначала те, с кем у него есть общие треки в твоей музыке (Любимые и
/// история: совместный трек = связь), по числу общих треков; потом похожие от сервиса. На ПК (`lib/artist-similar.ts`)
/// источник шире — вся карта исполнителей (`artist_graph`: ещё подписки и похожие сервисов); iPhone — её подмножество
/// «только общие треки», пока карты на телефоне нет. Порядок «свои → сервис» и правило без повторов — общие.
enum SimilarArtists {
    static let limit = 20

    /// Соседи по совместным трекам: другие исполнители тех треков, где есть этот; ключ — ref, иначе имя.
    static func fromTracks(_ tracks: [Track], artistRef: String) -> [(artist: ArtistRef, shared: Int)] {
        var counts: [String: (ArtistRef, Int, Int)] = [:]
        var seenTracks = Set<String>()
        for (index, track) in tracks.enumerated() where seenTracks.insert(track.ref).inserted {
            guard track.artists.contains(where: { $0.ref == artistRef }) else { continue }
            for other in track.artists where other.ref != artistRef && !other.ref.isEmpty {
                let current = counts[other.ref] ?? (other, 0, index)
                counts[other.ref] = (current.0.avatarURL == nil ? other : current.0, current.1 + 1, current.2)
            }
        }
        return counts.values
            .sorted { $0.1 != $1.1 ? $0.1 > $1.1 : $0.2 < $1.2 }
            .map { (artist: $0.0, shared: $0.1) }
    }

    /// Итог: свои связи, потом похожие сервиса без повторов и без самого исполнителя; не больше `limit`.
    static func merge(own: [ArtistRef], service: [Artist], artistRef: String) -> [Artist] {
        var seen: Set<String> = [artistRef]
        var out: [Artist] = []
        for a in own where seen.insert(a.ref).inserted {
            out.append(Artist(ref: a.ref, name: a.name, avatarURL: a.avatarURL, followers: nil, url: nil))
        }
        for a in service where seen.insert(a.ref).inserted {
            out.append(a)
        }
        return Array(out.prefix(limit))
    }
}

/// Число коротко, до одной цифры после запятой, на языке Sonar (не региона телефона): ru «109,3 тыс.», en «109.3K».
/// Как ПК `lib/format.ts` `compact`.
enum CompactNumber {
    static func format(_ n: Int, lang: Lang) -> String {
        n.formatted(.number.notation(.compactName).precision(.fractionLength(0 ... 1)).locale(Locale(identifier: lang.rawValue)))
    }
}
