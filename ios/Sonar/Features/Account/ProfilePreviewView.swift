import SwiftUI

/// В предпросмотре нет локальных подстановок или запросов от имени другого
/// аккаунта. Даже страницы Любимых приходят из проекции выбранного зрителя.
struct ProfilePreviewView: View {
    var store = FriendsStore.shared
    @Environment(OfflineMode.self) private var offline
    @State private var viewer: FriendsStore.Viewer = .guest
    @State private var retry = 0
    @State private var loaded: Request?
    @State private var profile: FriendProfile?
    @State private var extra = [InboxCard]()
    @State private var cursor: Int?
    @State private var failed = false
    @State private var pageFailed = false
    @State private var paging = false

    private struct Request: Equatable {
        let viewer: FriendsStore.Viewer
        let scope: FriendsStore.Scope
        let offline: Bool
        let retry: Int
    }

    private var request: Request {
        Request(viewer: viewer, scope: store.scope, offline: offline.isOn, retry: retry)
    }

    var body: some View {
        let current = request
        SystemScreen(title: t("Как видят мой профиль"), wrapTitle: true) {
            SystemSection {
                SystemChoiceRow(icon: .user, title: t("Чьими глазами"),
                                options: FriendsStore.Viewer.allCases.map { .init(id: $0, title: t($0.title)) },
                                selection: $viewer)
            }
            if current.offline {
                SystemSection { SystemRow(icon: .cloudOff, title: t("Для предпросмотра нужен интернет")) }
            } else if !store.available {
                SystemSection { SystemRow(title: t("Войди в аккаунт Sonar, чтобы открыть профиль")) }
            } else if loaded != current {
                ProgressView().frame(maxWidth: .infinity, minHeight: 88)
            } else if failed {
                SystemSection {
                    SystemButtonRow(icon: .refresh, title: t("Повторить"),
                                    subtitle: t("Не удалось получить профиль с сервера")) { retry &+= 1 }
                }
            } else if current.viewer == .blocked {
                SystemSection(title: t("Если ты заблокировал человека")) {
                    SystemRow(icon: .lock, title: t("Профиль не виден из заблокированного аккаунта"),
                              subtitle: t("По открытой ссылке без входа видны те же разделы, что и гостю."))
                }
            } else if let profile {
                contents(profile, current)
            }
        }
        .task(id: current) {
            loaded = nil
            profile = nil
            failed = false
            pageFailed = false
            paging = false
            extra = []
            cursor = nil
            guard store.available, !current.offline else { return }
            do {
                let value = try await store.preview(current.viewer)
                guard !Task.isCancelled, current == request else { return }
                profile = value
                if let likes = value?.likes, let count = likes.count, let rows = likes.tracks, rows.count < count {
                    cursor = rows.count
                }
            } catch {
                guard !Task.isCancelled, current == request else { return }
                failed = true
            }
            loaded = current
        }
    }

    @ViewBuilder private func contents(_ page: FriendProfile, _ current: Request) -> some View {
        SystemSection(title: t(current.viewer == .guest ? "Так твой профиль увидят по ссылке" : "Так твой профиль увидят друзья")) {
            HStack {
                FriendAvatar(member: .init(username: page.username, displayName: page.displayName, avatarURL: page.avatarURL), size: 54)
                SystemRow(title: page.displayName.isEmpty ? "@" + page.username : page.displayName,
                          subtitle: page.displayName.isEmpty ? nil : "@" + page.username)
            }.padding(.leading, 16)
            if let now = page.nowPlaying ?? page.lastPlayed?.track {
                RowDivider()
                SystemRow(title: t(page.nowPlaying == nil ? "Последний трек в профиле" : "Сейчас слушает"),
                          subtitle: now.title + " · " + now.artist)
            }
        }
        if let people = page.friends, !people.users.isEmpty {
            SystemSection(title: t("Друзья") + " · \(people.count)") {
                ForEach(people.users) { user in SystemRow(title: user.displayName, subtitle: "@" + user.username) }
            }
        }
        if let stats = page.stats {
            SystemSection(title: t("Статистика")) {
                SystemRow(title: t("Прослушивания"), value: String(stats.plays))
                SystemRow(title: t("Длительность"), value: TrackRow.time(stats.totalMs))
                SystemRow(title: t("Треки"), value: String(stats.tracks))
                SystemRow(title: t("Исполнители"), value: String(stats.artists))
            }
        }
        if let artists = page.topArtists, !artists.isEmpty {
            SystemSection(title: t("Чаще всего слушает")) {
                ForEach(artists.indices, id: \.self) { i in SystemRow(title: artists[i].name) }
                if let tracks = page.topTracks, !tracks.isEmpty {
                    RowDivider()
                    ForEach(tracks.indices, id: \.self) { i in SystemRow(title: tracks[i].title, subtitle: tracks[i].artist) }
                }
            }
        }
        if let tracks = page.likes?.tracks, !tracks.isEmpty {
            let list = tracks + extra
            Text(t("Любимые") + " · \(page.likes?.count ?? list.count)").sonarFont(.h2).foregroundStyle(Theme.text)
            LazyVStack(alignment: .leading, spacing: 0) {
                ForEach(list.indices, id: \.self) { i in SystemRow(title: list[i].title, subtitle: list[i].artist) }
                if let cursor {
                    let n = tracksCount(max(0, (page.likes?.count ?? list.count) - list.count))
                    SystemButtonRow(icon: pageFailed ? .refresh : .plus,
                                    title: pageFailed ? t("Повторить") : t("и ещё {n}", ["n": n]), enabled: !paging) {
                        Task { await more(after: cursor, current) }
                    }
                }
            }
        }
        if let playlists = page.playlists, !playlists.isEmpty {
            SystemSection(title: t("Плейлисты") + " · \(page.playlistCount ?? playlists.count)") {
                ForEach(playlists) { list in SystemRow(title: list.name, subtitle: tracksCount(list.trackCount)) }
            }
        }
    }

    private func more(after: Int, _ current: Request) async {
        guard current == request, loaded == current, !paging, cursor == after else { return }
        paging = true
        defer { if current == request { paging = false } }
        do {
            let page = try await store.previewLikes(current.viewer, after: after)
            guard current == request, loaded == current, cursor == after else { return }
            var seen = Set(((profile?.likes?.tracks ?? []) + extra).map(\.ref))
            extra += page.tracks.filter { seen.insert($0.ref).inserted }
            cursor = page.next.flatMap { $0 > after ? $0 : nil }
            pageFailed = false
        } catch {
            guard current == request else { return }
            // Старую страницу больше нельзя считать доступной.
            if let api = error as? APIError, [403, 404].contains(api.status) { retry &+= 1 }
            else { pageFailed = true }
        }
    }
}
