import Foundation

/// Сверка по ref в сохранённом порядке. Те же правила в playlist-compare.ts и PlaylistCompare.kt.
struct PlaylistCompare: Sendable {
    enum Group: String, CaseIterable, Sendable {
        case common = "Общие треки"
        case first = "Только в первом"
        case second = "Только во втором"
        case both = "Оба целиком"
    }

    struct Input: Equatable, Sendable {
        let name: String
        let tracks: [Track]
        let limited: Bool
        var admitted: ArraySlice<Track> { tracks.prefix(limited ? PlaylistCompare.freeRows : tracks.count) }
    }

    static let freeRows = 500
    private var groups: [Group: [Track]] = [:]
    let excluded: Int

    init(_ first: Input, _ second: Input, repeats: Bool) {
        let a = first.admitted, b = second.admitted
        excluded = first.tracks.count + second.tracks.count - a.count - b.count
        let left = Set(a.map(\.ref)), right = Set(b.map(\.ref))
        var seen = Set<String>()
        for track in a where repeats || seen.insert(track.ref).inserted {
            groups[.both, default: []].append(track)
            groups[right.contains(track.ref) ? .common : .first, default: []].append(track)
        }
        for track in b where repeats || seen.insert(track.ref).inserted {
            groups[.both, default: []].append(track)
            if !left.contains(track.ref) { groups[.second, default: []].append(track) }
        }
    }

    subscript(_ group: Group) -> [Track] { groups[group] ?? [] }
}
