import Foundation

/// Что волне, Главной и конвертеру нужно от сервисов. В приложении это `MusicCore`
/// (`MusicCore+Shared.swift`), в тестах — заглушка без сети.
protocol MusicSource: Sendable {
    /// Похожие на трек (`sc:` — related SoundCloud, `ym:` — similar Яндекса).
    func similar(to ref: String, limit: Int) async throws -> [Track]
    /// Популярные треки исполнителя (`sca:` / `yma:`).
    func artistTop(_ ref: String, limit: Int) async throws -> [Track]
    /// Альбомы и синглы исполнителя.
    func artistAlbums(_ ref: String) async throws -> [Album]
    /// Новинки Яндекса — когда у своих исполнителей свежего нет. Яндекс не подключён — пусто.
    func newReleases(limit: Int) async throws -> [Album]
    func search(_ query: String, in service: Service, limit: Int) async throws -> [Track]
    /// «Свежее» Sonar Mix (docs/PACK_2.md §4): треки новинок исполнителей с датой выхода (`YYYY-MM-DD`).
    func freshReleases(artists: [String]) async -> [DatedTrack]
}

/// Трек и дата его выхода — сырьё «Свежего» (`WaveMath.freshPool` отбирает по дате и прослушиваниям).
struct DatedTrack: Sendable {
    let track: Track
    /// `YYYY-MM-DD`; nil — сервис даты не дал (такой трек «Свежее» не берёт).
    let released: String?
}

extension MusicSource {
    /// Источник без новинок (тестовые заглушки) — «Свежего» нет, волна доберёт похожими.
    func freshReleases(artists: [String]) async -> [DatedTrack] { [] }
}

/// Один клиент стримингового сервиса: SoundCloud, Яндекс, YouTube Music, Spotify; новые сервисы реестра
/// (`ServiceRegistry`) подключаются сюда же. `MusicCore` пока выбирает клиента сам, по строке сервиса.
protocol MusicProvider: Sendable {
    /// Строка реестра этого клиента.
    static var serviceID: ServiceID { get }
    /// Проверка ключей и аккаунт для экрана «Сервисы».
    func account() async throws -> ServiceAccount
    /// Исполнители, альбомы и плейлисты для вкладок поиска.
    func searchMore(_ query: String, limit: Int) async throws -> (artists: [Artist], albums: [Album], playlists: [ServicePlaylist])
}

extension SoundCloud: MusicProvider {
    static var serviceID: ServiceID { .sc }
}

extension Yandex: MusicProvider {
    static var serviceID: ServiceID { .ym }
}

extension YouTube: MusicProvider {
    static var serviceID: ServiceID { .yt }
}

/// Spotify — только метаданные (на iPhone не играет, `stream` даёт «нужен резервный сервис»).
extension Spotify: MusicProvider {
    static var serviceID: ServiceID { .sp }
}

/// Параллельно позвать сервис для каждого элемента, ответы — в том же порядке; ошибка — nil.
func concurrentMap<T: Sendable, R: Sendable>(_ items: [T], limit: Int = .max,
                                             _ call: @escaping @Sendable (T) async throws -> R) async -> [R?] {
    await withTaskGroup(of: (Int, R?).self) { group in
        var out = [R?](repeating: nil, count: items.count)
        var next = 0
        // не больше `limit` запросов разом: следующий стартует, когда закончился один из идущих
        while next < items.count, next < max(1, limit) {
            let (i, item) = (next, items[next])
            group.addTask { (i, try? await call(item)) }
            next += 1
        }
        for await (i, value) in group {
            out[i] = value
            if next < items.count {
                let (j, item) = (next, items[next])
                group.addTask { (j, try? await call(item)) }
                next += 1
            }
        }
        return out
    }
}
