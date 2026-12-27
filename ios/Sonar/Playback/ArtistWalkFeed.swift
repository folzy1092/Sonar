import Foundation

/// Источник треков «прогулки» (`ArtistWalk`): с каждой остановки — топ исполнителя из сервиса, соседи — «Похожие»
/// (свои связи из Любимых и истории, потом сервис; как на странице исполнителя). Плеер зовёт `more()`, когда до
/// конца очереди мало треков (`PlaybackEngine.topUpWalk`); `ended` — идти больше некуда, дальше «Авто похожие».
@MainActor
final class ArtistWalkFeed {
    /// Сколько треков спрашивать у сервиса: часть отсеется (👎, «Никогда», уже сыгранные).
    private static let ask = 16

    let origin: Artist
    private(set) var ended = false
    private var walk = ArtistWalk()
    private var originNeighbors: [Artist]?

    /// `neighbors` — «Похожие», уже собранные экраном исполнителя (не спрашивать сервис второй раз).
    init(origin: Artist, neighbors: [Artist]? = nil) {
        self.origin = origin
        originNeighbors = neighbors
    }

    /// Первая порция: сам исполнитель, пусто — сразу к соседям.
    func first() async -> [Track] {
        let own = await visit(origin, neighbors: originNeighbors)
        return own.isEmpty ? await more() : own
    }

    /// Следующая остановка; пустые соседи пропускаются (не больше `ArtistWalk.hopTries` подряд).
    func more() async -> [Track] {
        for _ in 0..<ArtistWalk.hopTries {
            guard let next = walk.nextStop() else {
                ended = true
                return []
            }
            let picked = await visit(next, neighbors: nil)
            if !picked.isEmpty { return picked }
        }
        return []
    }

    private func visit(_ artist: Artist, neighbors known: [Artist]?) async -> [Track] {
        let top = (try? await MusicCore.shared.artistTop(artist.ref, limit: Self.ask)) ?? []
        guard !top.isEmpty else {
            walk.mark(artist.ref)
            return []
        }
        let service = known == nil ? await MusicCore.shared.similarArtists(artist.ref) : []
        let own = SimilarArtists.fromTracks(LibraryStore.shared.liked + PlayHistory.shared.recommendationRecent, artistRef: artist.ref)
            .map(\.artist)
        let neighbors = known ?? SimilarArtists.merge(own: own, service: service, artistRef: artist.ref)
        walk.arrive(artist.ref, neighbors: neighbors)
        let prefs = SettingsStore.shared.artistPrefs
        return walk.pick(top) { track in
            LibraryStore.shared.isDisliked(track.ref) || ArtistPrefs.level(prefs, track: track) == .never
        }
    }
}
