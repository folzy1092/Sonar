import Foundation

extension MusicCore {
    /// Поиск по жанру не смешивает сервисы и не прогоняет песни через ранжирование по названию.
    func genreTracks(_ genre: SearchGenre, in service: Service) async throws -> [Track] {
        try Task.checkCancellation()
        guard !OfflineFlag.isOn else { throw CancellationError() }
        switch service {
        case .soundcloud:
            let rows = try await withPublicSoundCloud { client in
                try await client.genreTracks(genre)
            }
            try Task.checkCancellation()
            return keep(rows)
        case .yandex:
            return try await withYandexMetadata { try await $0.genreTracks(genre) }
        case .youtube:
            return []
        }
    }
}

extension SoundCloud {
    static func genreRows(_ candidates: [JSONValue], for genre: SearchGenre) -> [JSONValue] {
        var seen = Set<Int>()
        return candidates.filter { row in
            guard let id = row["id"].int, row["title"].string != nil, row["policy"].string != "BLOCK",
                  genre.matches(primary: row["genre"].string, tags: row["tag_list"].string) else { return false }
            return seen.insert(id).inserted
        }
    }

    func genreTracks(_ genre: SearchGenre) async throws -> [JSONValue] {
        var chart: [JSONValue] = []
        do {
            let page = try await genreChart(genre.chartKey)
            chart = Self.genreRows(page, for: genre)
        } catch {
            try Task.checkCancellation()
            guard !(error is CancellationError), !OfflineFlag.isOn else { throw CancellationError() }
            if let http = error as? ServiceError, http.httpStatus == 429 || http.httpStatus == 401 { throw error }
        }
        if chart.count >= 20 { return Array(chart.prefix(50)) }
        // Чарт доступен не для всех регионов. Берём кандидатов из подборок,
        // но каждый трек проверяем отдельно, даже если название плейлиста совпало.
        do {
            try Task.checkCancellation()
            let extra = try await genrePlaylistSample(genre.playlistSeed)
            return Array(Self.genreRows(chart + extra, for: genre).prefix(50))
        } catch {
            try Task.checkCancellation()
            guard !chart.isEmpty else { throw error }
            return chart
        }
    }
}

extension Yandex {
    func genreTracks(_ genre: SearchGenre) async throws -> [Track] {
        // Используем жанр альбома. Запросов к радио и изменений истории прослушивания здесь нет.
        let candidates = try await genrePlaylistSample(genre.rawValue)
        var seen = Set<String>()
        return Array(candidates.filter {
            $0.available && genre.matches(primary: $0.tags) && seen.insert($0.ref).inserted
        }.prefix(50))
    }
}
