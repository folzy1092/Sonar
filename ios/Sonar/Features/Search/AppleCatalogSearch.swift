import SwiftUI

struct AppleCatalogSearch: View {
    private struct Entry: Decodable, Identifiable {
        let id: String
        let title: String
        let artist: String
    }

    private struct Reply: Decodable {
        struct ArtistPage: Decodable {
            let title: String
            let albums: [Entry]
        }
        let items: [Entry]?
        let item: ArtistPage?
    }

    private enum Kind: String, CaseIterable {
        case track, album, artist, playlist

        var title: String {
            switch self {
            case .track: "Треки"
            case .album: "Альбомы"
            case .artist: "Артисты"
            case .playlist: "Плейлисты"
            }
        }
    }

    var provider: ExternalCatalogLink.Provider = .apple
    var query: String? = nil
    var artistID: String? = nil
    var storefront = "us"
    let openImport: (String) -> Void

    @State private var expanded = false
    @State private var busy = false
    @State private var heading = ""
    @State private var rows: [Entry] = []
    @State private var message = ""
    @State private var kind = Kind.track
    @State private var task: Task<Void, Never>?

    var body: some View {
        VStack(alignment: .leading, spacing: Sp.s2) {
            if !expanded {
                SecondaryButton(title: provider.name) { load(artistID == nil ? .track : .album, artist: artistID) }
            } else {
                if query != nil {
                    HStack {
                        ForEach(Kind.allCases.filter { provider == .deezer || $0 != .playlist }, id: \.self) { kind in
                            SecondaryButton(title: t(kind.title)) { load(kind) }
                                .disabled(busy)
                        }
                    }
                }
                if !heading.isEmpty { Text(heading).sonarFont(.sub) }
                if busy { ProgressView() }
                if !message.isEmpty { HintCard(icon: .info, text: message) }
                ForEach(rows) { row in
                    SecondaryButton(title: row.artist.isEmpty ? row.title : row.title + " · " + row.artist) {
                        guard !OfflineFlag.isOn, row.id.range(of: "^[0-9]{1,24}$", options: .regularExpression) != nil else { return }
                        if kind == .artist { load(.album, artist: row.id) }
                        else if provider == .deezer { openImport("https://www.deezer.com/\(kind.rawValue)/\(row.id)") }
                        else {
                            let path = kind == .track ? "song" : "album"
                            openImport("https://music.apple.com/\(storefront)/\(path)/-/\(row.id)")
                        }
                    }
                }
            }
        }
        .onDisappear { task?.cancel() }
    }

    private func load(_ next: Kind, artist: String? = nil) {
        guard !busy, !OfflineFlag.isOn else { return }
        expanded = true
        message = ""
        rows = []
        heading = ""
        kind = next
        let account = AccountStore.shared
        guard let base = account.apiBaseURL, let token = account.sessionToken else {
            message = t(AppleCatalogImport.login)
            return
        }
        let route = provider == .deezer ? "catalog/deezer" : "catalog/itunes"
        var body = ["kind": artist == nil ? next.rawValue : "artist"]
        if provider == .apple { body["storefront"] = storefront }
        if let artist { body["id"] = artist } else { body["query"] = query }
        let owner = RemoteLibraryScope.ownerKey, offlineRevision = OfflineFlag.revision
        busy = true
        task = Task { @MainActor in
            defer { busy = false }
            @MainActor func current() -> Bool {
                !Task.isCancelled && offlineRevision == OfflineFlag.revision && owner == RemoteLibraryScope.ownerKey
                    && account.sessionToken == token
            }
            do {
                let reply: Reply = try await APIClient(base: base, token: token).send("POST", route, body: body)
                guard current() else { return }
                rows = reply.items ?? reply.item?.albums ?? []
                heading = reply.item?.title ?? ""
                if rows.isEmpty { message = t("Ничего не нашлось") }
            } catch {
                if current() { message = t(provider == .apple ? AppleCatalogImport.appleUnavailable : AppleCatalogImport.unavailable) }
            }
        }
    }
}
