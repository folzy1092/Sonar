import Foundation

/// Sonar returns catalogue metadata only. Never hand a preview, song URL or Apple ref to the player.
enum AppleCatalogImport {
    struct Collection: Decodable, Sendable {
        var provider: String
        var source: String
        var album: Bool
        var title: String
        var owner: String
        var cover_url: String?
        var total: Int
        var complete: Bool
        var tracks: [Row]
    }

    struct Capabilities: Decodable, Sendable {
        struct Provider: Decodable, Sendable {
            let playlist_import: Bool
            let itunes: Bool?
        }
        let providers: [String: Provider]
    }

    struct Row: Decodable, Sendable {
        var id: String
        var title: String
        var artist: String
        var duration_ms: Int
        var cover_url: String?
    }

    static let invalid = "Не удалось проверить ответ каталога"
    static let login = "Для импорта войди в аккаунт Sonar"
    static let appleUnavailable = "Каталог Apple Music недоступен на сервере Sonar"
    static let unavailable = "Импорт этого сервиса в Sonar пока недоступен"

    static func read(_ link: ExternalCatalogLink, client: APIClient) async throws -> ImportSource {
        guard link.collectionKey != nil else { throw ServiceError(message: invalid) }
        guard let token = client.token, !token.isEmpty else { throw ServiceError(message: login) }
        let reply: Collection
        do {
            let caps: Capabilities = try await client.send("GET", "catalog/capabilities")
            let provider = caps.providers[link.provider.rawValue]
            let publicITunes = link.provider == .apple && link.kind != "playlist" && provider?.itunes == true
            guard provider?.playlist_import == true || publicITunes else {
                throw ServiceError(message: link.provider == .apple ? appleUnavailable : unavailable)
            }
            try Task.checkCancellation()
            var requestClient = client
            requestClient.requestTimeout = 45 // catalogue pagination has a total 35 s server deadline
            reply = try await requestClient.send("POST", "catalog/import", body: ["url": link.url])
        } catch let error as APIError {
            if error.isUnauthorized { throw ServiceError(message: login) }
            switch error.code {
            case "catalog_unavailable", "not_found": throw ServiceError(message: link.provider == .apple ? appleUnavailable : unavailable)
            case "bad_response", "invalid_response": throw ServiceError(message: invalid)
            case "invalid_link": throw ServiceError(message: "Перенести можно только плейлист или альбом")
            default: throw error
            }
        }
        try Task.checkCancellation()
        return try convert(reply, expected: link)
    }

    static func convert(_ item: Collection, expected: ExternalCatalogLink) throws -> ImportSource {
        guard item.provider == expected.provider.rawValue,
              let key = expected.collectionKey, let stableSource = expected.collectionSource,
              ExternalCatalogLink.parse(item.source)?.collectionKey == key, item.album == (expected.kind == "album"),
              !item.title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              item.total >= item.tracks.count, item.tracks.count <= 2000,
              !item.complete || item.total == item.tracks.count,
              item.total <= Int(Int32.max) else { throw ServiceError(message: invalid) }
        let rows = try item.tracks.map { row in
            guard (1...24).contains(row.id.utf8.count),
                  row.id.utf8.allSatisfy({ (48...57).contains($0) }),
                  !row.title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  row.duration_ms >= 0 else { throw ServiceError(message: invalid) }
            return Track(ref: "catalog:\(item.provider):" + row.id, title: row.title, artist: row.artist,
                         artists: [], album: nil, durationMs: row.duration_ms, coverURL: cover(row.cover_url),
                         url: nil, explicit: false, available: false)
        }
        let head = ImportHead(service: nil, album: item.album, title: item.title, owner: item.owner,
                              coverURL: cover(item.cover_url), total: item.total, source: stableSource,
                              catalog: expected.provider, partial: !item.complete)
        return ImportSource(head: head, tracks: rows)
    }

    private static func cover(_ raw: String?) -> String? {
        guard let raw, raw.utf8.count <= 2048, let c = URLComponents(string: raw), c.scheme == "https",
              let host = c.host?.lowercased(), host.hasSuffix(".mzstatic.com"),
              c.user == nil, c.password == nil, c.port == nil else { return nil }
        return raw
    }
}
