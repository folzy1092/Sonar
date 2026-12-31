import SwiftUI

/// The catalogue selects metadata, never a playable provider or an account to connect.
enum CatalogSearchPresentation {
    static let disclaimer = "Sonar ищет доступную запись в твоих сервисах."
    static let fileOnly = "Поиск в этом каталоге недоступен. Можно перенести список из файла."
    static let catalogOnly = "Каталог и перенос"
    static let fileImport = "Перенос из файла"
    static let noDirectPlayback = "Прямое воспроизведение из сервиса недоступно."
    static let linksAndFile = "Ссылки и импорт файла"
    static let albumSearch = "Поиск и альбомы · плейлисты из файла"
    static let fullCatalog = "Поиск, альбомы и плейлисты"
    static let searchAndFile = "Поиск · импорт из файла"
    static let playlistAndFile = "Плейлисты и файлы"
    static let pending = "Проверяю доступ к каталогу…"
    static let offline = "Каталог недоступен в офлайне"
    static let accountRequired = "Войти в Sonar для каталога"
    static let catalogError = "Не удалось проверить доступ к каталогу. Можно повторить или импортировать файл."
    static let catalogUnknown = "Статус каталога неизвестен"
    static let statusError = "Не удалось проверить доступ к каталогу"

    enum Category: String, Sendable {
        case track, album, artist, playlist

        var icon: IconName {
            switch self { case .track: .music; case .album: .album; case .artist: .user; case .playlist: .queue }
        }
    }

    static func kinds(_ provider: ExternalCatalogLink.Provider) -> [SearchView.Kind] {
        switch provider {
        case .apple: [.tracks, .albums, .artists]
        case .deezer: [.tracks, .albums, .artists, .playlists]
        case .vk: []
        }
    }

    static func category(_ selection: SearchView.Kind, provider: ExternalCatalogLink.Provider) -> Category? {
        guard kinds(provider).contains(selection) else { return nil }
        switch selection {
        case .tracks: return .track
        case .albums: return .album
        case .artists: return .artist
        case .playlists: return .playlist
        case .all: return nil
        }
    }

    static func asset(_ provider: ExternalCatalogLink.Provider) -> String {
        switch provider { case .apple: "CatalogAppleMusic"; case .deezer: "CatalogDeezer"; case .vk: "CatalogVKMusic" }
    }

    static func validID(_ id: String, provider: ExternalCatalogLink.Provider) -> Bool {
        switch provider {
        case .apple: id.range(of: "^[0-9]{1,24}$", options: .regularExpression) != nil
        case .deezer: id.range(of: "^[1-9][0-9]{0,18}$", options: .regularExpression) != nil && Int64(id) != nil
        case .vk: false
        }
    }

    static func importURL(_ id: String, kind: Category, provider: ExternalCatalogLink.Provider, storefront: String) -> String? {
        guard validID(id, provider: provider), kind != .artist else { return nil }
        let url: String
        switch provider {
        case .apple:
            guard kind != .playlist, storefront.range(of: "^[a-z]{2}$", options: .regularExpression) != nil else { return nil }
            let path = kind == .track ? "song" : "album"
            url = "https://music.apple.com/\(storefront)/\(path)/-/\(id)"
        case .deezer:
            url = "https://www.deezer.com/\(kind.rawValue)/\(id)"
        case .vk: return nil
        }
        return ExternalCatalogLink.parse(url)?.importSourceURL
    }

    // Only the existing Apple artwork contract is allowed; catalogue responses normally
    // return no artwork until its display is authorized. Never follow arbitrary media URLs.
    static func artwork(_ raw: String?) -> String? {
        guard let raw, raw.utf8.count <= 2048, let c = URLComponents(string: raw),
              c.scheme == "https", c.user == nil, c.password == nil, c.port == nil,
              c.host?.range(of: "^[a-z0-9-]+\\.mzstatic\\.com$", options: .regularExpression) != nil,
              c.path.range(of: "\\.(?:png|jpe?g|webp|avif)$", options: [.regularExpression, .caseInsensitive]) != nil,
              c.query == nil, c.fragment == nil else { return nil }
        return raw
    }
}

struct CatalogCapabilitySnapshot: Decodable, Sendable {
    struct Provider: Decodable, Sendable {
        let itunes: Bool?
        let search: Bool?
        let playlist_import: Bool?
    }
    let providers: [String: Provider]

    func searchAvailability(_ provider: ExternalCatalogLink.Provider) -> Bool? {
        if provider == .vk { return false }
        guard let access = providers[provider.rawValue] else { return nil }
        switch provider {
        case .apple: return access.itunes
        case .deezer: return access.search
        case .vk: return false
        }
    }

    func permitsSearch(_ provider: ExternalCatalogLink.Provider) -> Bool { searchAvailability(provider) == true }

    func permitsImport(_ provider: ExternalCatalogLink.Provider, kind: CatalogSearchPresentation.Category) -> Bool {
        guard kind != .artist else { return false }
        switch provider {
        case .apple: return kind == .playlist ? providers[provider.rawValue]?.playlist_import == true : providers[provider.rawValue]?.itunes == true
        case .deezer: return providers[provider.rawValue]?.playlist_import == true
        case .vk: return false
        }
    }

    func summary(_ provider: ExternalCatalogLink.Provider) -> String? {
        if provider == .vk { return CatalogSearchPresentation.linksAndFile }
        guard let search = searchAvailability(provider), let playlists = providers[provider.rawValue]?.playlist_import else { return nil }
        switch (provider, search, playlists) {
        case (.apple, true, true): return CatalogSearchPresentation.fullCatalog
        case (.apple, true, false): return CatalogSearchPresentation.albumSearch
        case (.deezer, true, true): return CatalogSearchPresentation.catalogOnly
        case (.deezer, true, false): return CatalogSearchPresentation.searchAndFile
        case (_, false, true): return CatalogSearchPresentation.playlistAndFile
        default: return CatalogSearchPresentation.fileImport
        }
    }
}

struct AppleCatalogSearch: View {
    private struct Entry: Decodable, Identifiable {
        let id: String
        let title: String
        let artist: String
        let cover_url: String?
    }

    private struct Reply: Decodable {
        struct ArtistPage: Decodable {
            let title: String
            let albums: [Entry]
        }
        let items: [Entry]?
        let item: ArtistPage?
    }

    private struct Request: Equatable {
        let provider: ExternalCatalogLink.Provider
        let kind: CatalogSearchPresentation.Category?
        let query: String?
        let artist: String?
        let storefront: String
        let owner: String
        let offlineRevision: UInt64
        let retry: UInt64
    }

    var provider: ExternalCatalogLink.Provider = .apple
    var query: String? = nil
    var artistID: String? = nil
    var storefront = "us"
    var category: SearchView.Kind = .tracks
    let openImport: (String) -> Void

    @Environment(OfflineMode.self) private var offline
    @Environment(\.openURL) private var openURL
    @State private var busy = false
    @State private var heading = ""
    @State private var rows: [Entry] = []
    @State private var message = ""
    @State private var retryable = false
    @State private var retry: UInt64 = 0
    @State private var selectedArtist: String?
    @State private var rendered: Request?
    @State private var renderedScope: RemoteLibraryScope?
    @State private var renderedCapabilities: CatalogCapabilitySnapshot?

    private var request: Request {
        let artist = selectedArtist ?? artistID
        return Request(provider: provider,
                       kind: artist == nil ? CatalogSearchPresentation.category(category, provider: provider) : .album,
                       query: query, artist: artist, storefront: storefront.lowercased(),
                       owner: RemoteLibraryScope.ownerKey, offlineRevision: offline.revision, retry: retry)
    }

    var body: some View {
        let desired = request
        VStack(alignment: .leading, spacing: Sp.s2) {
            if selectedArtist != nil {
                Button { selectedArtist = nil } label: {
                    HStack(spacing: 8) {
                        SonarIcon(.back, size: 18)
                        Text(t("Артисты")).sonarFont(.body, weight: .medium)
                    }.foregroundStyle(Theme.text).frame(minHeight: 44)
                }.buttonStyle(PressableStyle(scale: 0.97))
            }
            if !heading.isEmpty, rendered == desired {
                Text(heading).sonarFont(.sub).foregroundStyle(Theme.text)
            }
            Text(t(CatalogSearchPresentation.disclaimer))
                .sonarFont(.small).foregroundStyle(Theme.textSecondary)
                .fixedSize(horizontal: false, vertical: true)
            if busy || rendered != desired {
                ProgressView().tint(Theme.textSecondary).frame(maxWidth: .infinity).padding(.vertical, Sp.s3)
            } else if !message.isEmpty {
                HintCard(icon: .info, text: message)
                if retryable {
                    Button { retry &+= 1 } label: {
                        HStack(spacing: 8) {
                            SonarIcon(.refresh, size: 18)
                            Text(t("Повторить")).sonarFont(.body, weight: .medium)
                        }.foregroundStyle(Theme.text).frame(minHeight: 44)
                    }.buttonStyle(PressableStyle(scale: 0.97))
                }
            } else if renderedScope?.isCurrent() == true {
                ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                    resultRow(row, kind: desired.kind ?? .track, desired: desired)
                }
            }
        }
        .task(id: desired) { await load(desired) }
    }

    private func resultRow(_ row: Entry, kind: CatalogSearchPresentation.Category, desired: Request) -> some View {
        let canImport = provider == .apple || renderedCapabilities?.permitsImport(provider, kind: kind) == true
        return Button {
            guard rendered == request, desired == request, renderedScope?.isCurrent() == true, !offline.isOn,
                  CatalogSearchPresentation.validID(row.id, provider: provider) else { return }
            if kind == .artist {
                selectedArtist = row.id
            } else if let url = CatalogSearchPresentation.importURL(row.id, kind: kind, provider: provider, storefront: storefront.lowercased()) {
                if canImport {
                    openImport(url)
                } else if let target = URL(string: url) {
                    openURL(target)
                }
            }
        } label: {
            HStack(spacing: 12) {
                if let artwork = CatalogSearchPresentation.artwork(row.cover_url) {
                    CoverImage(url: artwork).frame(width: TrackRow.coverSide, height: TrackRow.coverSide)
                } else {
                    SonarIcon(kind.icon, size: 22)
                        .foregroundStyle(Theme.textSecondary)
                        .frame(width: TrackRow.coverSide, height: TrackRow.coverSide)
                        .background(Theme.raised, in: RoundedRectangle(cornerRadius: 10))
                }
                VStack(alignment: .leading, spacing: 3) {
                    Text(row.title).sonarFont(.body, weight: .medium).foregroundStyle(Theme.text).lineLimit(2)
                    if !row.artist.isEmpty {
                        Text(row.artist).sonarFont(.small).foregroundStyle(Theme.textSecondary).lineLimit(2)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                SonarIcon(kind == .artist ? .chevronRight : canImport ? .transfer : .externalLink, size: 20)
                    .foregroundStyle(Theme.textSecondary)
                    .frame(width: 28)
            }
            .frame(minHeight: 44)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle(scale: 0.98))
        .accessibilityHint(kind == .artist ? t("Альбомы") : canImport ? t("Проверить и перенести") : t("Открыть в {service}", ["service": t(provider.name)]))
    }

    @MainActor private func load(_ desired: Request) async {
        rows = []
        heading = ""
        message = ""
        retryable = false
        rendered = desired
        renderedScope = nil
        renderedCapabilities = nil
        busy = false
        guard !offline.isOn, desired.provider != .vk, desired.kind != nil else { return }
        guard desired.artist != nil || desired.query?.isEmpty == false else { return }
        let account = AccountStore.shared
        guard let base = account.apiBaseURL, let token = account.sessionToken,
              let scope = RemoteLibraryScope.capture(soundCloud: false) else {
            message = t(AppleCatalogImport.login)
            return
        }
        guard let kind = desired.kind else { return }
        let route = desired.provider == .deezer ? "catalog/deezer" : "catalog/itunes"
        var body = ["kind": desired.artist == nil ? kind.rawValue : "artist"]
        if desired.provider == .apple { body["storefront"] = desired.storefront }
        if let artist = desired.artist {
            guard CatalogSearchPresentation.validID(artist, provider: desired.provider) else { return }
            body["id"] = artist
        } else { body["query"] = desired.query }
        func current() -> Bool {
            !Task.isCancelled && request == desired && !offline.isOn && scope.isCurrent() && account.sessionToken == token
        }
        busy = true
        defer { if request == desired { busy = false } }
        do {
            // Search runs only when this provider is explicitly selected. Debounce typed queries.
            if desired.artist == nil { try await Task.sleep(for: .milliseconds(350)) }
            guard current() else { return }
            let client = APIClient(base: base, token: token)
            if desired.provider == .deezer {
                let capabilities: CatalogCapabilitySnapshot = try await client.send("GET", "catalog/capabilities")
                guard current() else { return }
                guard let permitted = capabilities.searchAvailability(.deezer) else {
                    message = t(CatalogSearchPresentation.catalogUnknown)
                    retryable = true
                    return
                }
                guard permitted else {
                    message = t(CatalogSearchPresentation.fileOnly)
                    return
                }
                renderedCapabilities = capabilities
            }
            let reply: Reply = try await client.send("POST", route, body: body)
            guard current() else { return }
            renderedScope = scope
            rows = (reply.items ?? reply.item?.albums ?? []).filter {
                CatalogSearchPresentation.validID($0.id, provider: desired.provider) && !$0.title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            }
            heading = reply.item?.title ?? ""
            if rows.isEmpty { message = t("Ничего не нашлось") }
        } catch {
            if current() {
                message = t(CatalogSearchPresentation.catalogError)
                retryable = true
            }
        }
    }
}
