import SwiftUI

/// «Поделиться» плейлистом или альбомом (`docs/PACK_2.md` §7, ПК — `lib/list-share-action.ts`): снимок уходит на
/// сервер, в лист «Поделиться» — ссылка `try-sonar.ru/p/<код>`. Без входа и в офлайне кода не выдать — тогда прежнее:
/// `fallback` (текст списка или ссылка сервиса) обычным `ShareLink`.
struct ListShareButton: View {
    let kind: String
    let name: String
    let tracks: [Track]
    var artist: String?
    var cover: String?
    var fallback: String?
    /// id своего плейлиста Sonar (не альбом, не Любимые): по нему ссылка остаётся живой — `ListShareLive`.
    var playlistID: String?
    var size: CGFloat = 52
    @Environment(OfflineMode.self) private var offline
    @Environment(Router.self) private var router
    @State private var sharing = false
    @State private var shareItem: ListShareItem?

    private var online: Bool { !offline.isOn && AccountStore.shared.signedIn }

    var body: some View {
        Group {
            if online {
                Button(action: share) {
                    ZStack {
                        SonarIcon(.share, size: 22).opacity(sharing ? 0 : 1)
                        if sharing { ProgressView().tint(Theme.text) }
                    }
                    .foregroundStyle(Theme.text)
                    .frame(width: size, height: size)
                    .background(Theme.raised.opacity(0.92), in: Circle())
                    .animation(Motion.quick, value: sharing)
                }
                .disabled(sharing)
            } else if let fallback {
                ShareLink(item: fallback) {
                    SonarIcon(.share, size: 22)
                        .foregroundStyle(Theme.text)
                        .frame(width: size, height: size)
                        .background(Theme.raised.opacity(0.92), in: Circle())
                }
            }
        }
        .buttonStyle(PressableStyle(scale: 0.92))
        .accessibilityLabel(t("Поделиться"))
        .sheet(item: $shareItem) { item in
            ActivitySheet(items: [item.url]) { _ in }
                .presentationDetents([.medium, .large])
        }
    }

    private func share() {
        guard let body = ListShare.body(kind: kind, name: name, tracks: tracks, artist: artist, cover: cover,
                                     playlistID: playlistID) else {
            router.say(t("Нечем делиться — в списке нет треков из сервисов"))
            return
        }
        sharing = true
        let lang = currentLang().rawValue
        Task {
            let result = await ShareLinkClient.listCode(body: body)
            sharing = false
            switch result {
            case let .success(code):
                ListShareLive.shared.remember(source: body["source"].string)
                if let url = ListShare.url(code: code, lang: lang) { shareItem = ListShareItem(url: url) }
            case .failure(.offline): router.say(t("В офлайне ссылку не сделать"))
            case .failure(.signedOut): router.say(t("Войди в аккаунт Sonar, чтобы делиться плейлистами"))
            case .failure(.timeout): router.say(t("Сервер Sonar не ответил. Попробуй ещё раз чуть позже."))
            case let .failure(.server(why)): router.say(t("Не получилось сделать ссылку: {error}", ["error": why]))
            }
        }
    }
}

private struct ListShareItem: Identifiable {
    let url: URL
    var id: String { url.absoluteString }
}
