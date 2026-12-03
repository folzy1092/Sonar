import Foundation

/// «Прогулка» от исполнителя (iPhone): Sonar Mix идёт от выбранного исполнителя по похожим — по `perStop` треков с
/// каждой остановки. Карты на телефоне нет, соседи остановки — «Похожие» со страницы исполнителя (свои связи из
/// Любимых и истории, потом сервис). Правила хода и отбора треков — те же, что у ПК `lib/artist-map/walk.ts`
/// (**менять в обоих местах**): следующая остановка — первый ещё не пройденный сосед последней остановки, нет его —
/// соседи предыдущей и так назад; треки — без сыгранных, повторов, недоступных и отсеянных (👎, «Никогда»).
struct ArtistWalk {
    /// Треков с одной остановки.
    static let perStop = 4
    /// Сколько остановок подряд пробовать, если у соседа не нашлось треков.
    static let hopTries = 4

    /// Пройденные остановки по порядку (ref исполнителя).
    private(set) var trail: [String] = []
    /// Пройденные и пустые остановки — туда больше не идём.
    private(set) var visited: Set<String> = []
    /// Уже поставленные в очередь треки.
    private(set) var served: Set<String> = []
    private var neighbors: [String: [Artist]] = [:]

    /// Пришли к исполнителю: запомнить остановку и её соседей.
    mutating func arrive(_ ref: String, neighbors list: [Artist]) {
        trail.append(ref)
        visited.insert(ref)
        neighbors[ref] = list
    }

    /// Остановка оказалась пустой (нет треков, сервис не ответил) — больше её не предлагать.
    mutating func mark(_ ref: String) {
        visited.insert(ref)
    }

    /// Куда идти дальше; nil — идти некуда.
    func nextStop() -> Artist? {
        for stop in trail.reversed() {
            if let next = neighbors[stop]?.first(where: { !$0.ref.isEmpty && !visited.contains($0.ref) }) {
                return next
            }
        }
        return nil
    }

    /// Треки остановки по правилам ПК; выбранные запоминаются как сыгранные.
    mutating func pick(_ tracks: [Track], skip: (Track) -> Bool = { _ in false }, limit: Int = perStop) -> [Track] {
        var out: [Track] = []
        for track in tracks {
            guard out.count < limit else { break }
            guard !served.contains(track.ref), track.available, !skip(track) else { continue }
            served.insert(track.ref)
            out.append(track)
        }
        return out
    }
}
