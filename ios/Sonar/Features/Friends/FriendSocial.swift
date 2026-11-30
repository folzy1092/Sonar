import SwiftUI

// Профиль друга: реакция на «сейчас играет» (PACK_2 §12) и «Микс на двоих» (§11). Как ПК `components/ReactRow.svelte`
// и `pages/UserPage.svelte` `duo()`. Соседей по карте исполнителей на iPhone нет — `near` и `extra` пустые.

/// Шесть эмодзи под «Сейчас слушает». Одному другу — не чаще раза в 30 с: кнопки гаснут и сами оживают.
struct FriendReactRow: View {
    let username: String
    let track: Track
    @Environment(Router.self) private var router
    @State private var inbox = InboxStore.shared
    @State private var picked = ""
    @State private var tick = 0

    var body: some View {
        let can = tick >= 0 && inbox.canReact(to: username)
        HStack(spacing: Sp.s1) {
            ForEach(InboxCore.reactions, id: \.self) { emoji in
                Button { Task { await send(emoji) } } label: {
                    Text(emoji).font(.system(size: 19))
                        .frame(width: Ctl.s, height: Ctl.s)
                        .background(picked == emoji && !can ? Theme.raised : .clear, in: Circle())
                }
                .buttonStyle(PressableStyle(scale: 0.9))
                .opacity(can || picked == emoji ? 1 : 0.35)
                .disabled(!can)
                .accessibilityLabel(can ? t("Отправить реакцию") + " \(emoji)" : t("Можно раз в 30 секунд"))
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel(t("Реакция"))
        .animation(.easeOut(duration: 0.2), value: can)
    }

    private func send(_ emoji: String) async {
        picked = emoji
        do {
            try await inbox.react(to: username, track: track, emoji: emoji)
        } catch {
            router.say(error.localizedDescription)
        }
        tick += 1
        try? await Task.sleep(for: .milliseconds(Int(InboxCore.reactGapMs) + 200))
        tick += 1
    }
}

/// Кнопка «Микс на двоих»: мои Любимые + что друг открыл в профиле (лайки, топ исполнителей).
struct DuoMixButton: View {
    let username: String
    let profile: FriendProfile?
    @Environment(Router.self) private var router

    var body: some View {
        Button(action: play) {
            HStack(spacing: Sp.s2) {
                SonarIcon(.shuffle, size: 16)
                Text(t("Микс на двоих")).sonarFont(.body, weight: .semibold)
            }
            .padding(.horizontal, Sp.s5).frame(height: Ctl.l)
            .foregroundStyle(Theme.text).background(Theme.raised, in: Capsule())
        }
        .buttonStyle(PressableStyle(scale: 0.96))
    }

    private func play() {
        let mix = DuoMix.mix(Self.input(friend: username, profile: profile))
        guard !mix.isEmpty else {
            router.say(t("Пока не из чего собрать — лайкни что-нибудь"))
            return
        }
        PlaybackEngine.shared.play(mix.map(\.track), at: 0, context: "duo:\(username)", tapped: true)
    }

    static func day(_ date: Date = Date()) -> String {
        let f = DateFormatter()
        f.calendar = Calendar(identifier: .gregorian)
        f.locale = Locale(identifier: "en_US_POSIX")
        f.timeZone = .current
        f.dateFormat = "yyyy-MM-dd"
        return f.string(from: date)
    }

    @MainActor
    static func input(friend: String, profile: FriendProfile?) -> DuoInput {
        let theirs = (profile?.likes?.tracks ?? []).map {
            DuoTrack(ref: $0.ref, title: $0.title, artist: $0.artist, coverURL: $0.coverURL, durationMs: $0.durationMs ?? 0)
        }
        let never = ArtistPrefs.decode(SettingsStore.shared.string(ArtistPrefs.key)).values
            .filter { $0.level == .never }.map(\.name)
        return DuoInput(day: day(), me: AccountStore.shared.user?.username ?? "", friend: friend,
                        mine: LibraryStore.shared.liked.map { DuoTrack($0) }, theirs: theirs,
                        theirArtists: (profile?.topArtists ?? []).map(\.name), near: [:], extra: [], never: never)
    }
}

/// «Предложить другу» из меню трека (PACK_2 §13): список друзей, тап — трек уходит ему карточкой.
/// Друг закрыл это в приватности (`privacy.queue_add`) — сервер ответит ошибкой, её и показываем.
struct SuggestToFriendSheet: View {
    let track: Track
    /// Сообщение для плашки: «Предложили …» или текст ошибки.
    let onDone: (String) -> Void
    @State private var friends = FriendsStore.shared
    @State private var sending: String?

    var body: some View {
        VStack(alignment: .leading, spacing: Sp.s3) {
            Text(t("Предложить другу")).sonarFont(.sub)
            Text(CopyText.track(track)).sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
            if let list = friends.list {
                if list.isEmpty {
                    Text(t("Друзей пока нет")).sonarFont(.small).foregroundStyle(Theme.textSecondary).padding(.top, Sp.s4)
                } else {
                    ScrollView {
                        LazyVStack(spacing: Sp.s1) {
                            ForEach(list) { friend in row(friend) }
                        }
                    }
                    .scrollIndicators(.hidden)
                }
            } else {
                ProgressView().frame(maxWidth: .infinity).padding(.top, Sp.s5)
            }
        }
        .task { await friends.refresh() }
    }

    private func row(_ friend: FriendMember) -> some View {
        Button { Task { await send(friend) } } label: {
            HStack(spacing: Sp.s3) {
                CoverImage(url: friend.avatarURL, cornerRadius: 20).frame(width: 40, height: 40)
                VStack(alignment: .leading, spacing: 1) {
                    Text(friend.displayName.isEmpty ? friend.username : friend.displayName).sonarFont(.body, weight: .medium).lineLimit(1)
                    Text("@" + friend.username).sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
                }
                Spacer(minLength: 0)
                if sending == friend.username { ProgressView() }
            }
            .padding(.vertical, Sp.s2)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle(scale: 0.98))
        .disabled(sending != nil)
    }

    private func send(_ friend: FriendMember) async {
        sending = friend.username
        defer { sending = nil }
        let name = friend.displayName.isEmpty ? friend.username : friend.displayName
        do {
            try await InboxStore.shared.suggest(to: friend.username, track: track)
            onDone(t("Предложили {name}: «{title}»", ["name": name, "title": track.title]))
        } catch {
            onDone(error.localizedDescription)
        }
    }
}
