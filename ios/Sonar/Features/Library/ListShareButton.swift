import SwiftUI

/// «Поделиться» плейлистом или альбомом (`docs/PACK_2.md` §7, ПК — `lib/list-share-action.ts`): снимок уходит на
/// сервер, в лист «Поделиться» — ссылка `try-sonar.ru/p/<код>`. Повторный тап — код из кэша без сети
/// (`ListCodeCache`); первый ждёт код не дольше `ListShareFlow.firstWait`, иначе сразу `fallback` (текст списка или
/// ссылка сервиса), а запрос доходит в фоне и кладёт код в кэш. Без входа и в офлайне — `fallback` обычным `ShareLink`.
/// (ПК кэш кода пока не держит.)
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
    @State private var gate = ShareAttemptGate()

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
        .onDisappear {
            gate.invalidate()
            sharing = false
        }
        .sheet(item: $shareItem) { item in
            ActivitySheet(items: item.items) { _ in }
                .presentationDetents([.medium, .large])
        }
    }

    private func share() {
        guard !sharing else { return }
        guard let body = ListShare.body(kind: kind, name: name, tracks: tracks, artist: artist, cover: cover,
                                     playlistID: playlistID) else {
            router.say(t("Нечем делиться — в списке нет треков из сервисов"))
            return
        }
        sharing = true
        let ticket = gate.begin()
        let lang = currentLang().rawValue
        Task {
            let outcome = await ShareLinkClient.shareList(body: body)
            // ушли с экрана или попытка уже закрыта — ничего не показываем (поздний код лишь лёг в кэш)
            guard gate.claim(ticket) else { return }
            sharing = false
            present(outcome, lang: lang)
        }
    }

    /// Короткая ссылка — в лист «Поделиться»; не успели, офлайн или сбой — сразу fallback (текст списка или ссылка
    /// сервиса), а если его нет — тост.
    private func present(_ outcome: ListShareOutcome, lang: String) {
        switch outcome {
        case let .ready(code, _):
            if let url = ListShare.url(code: code, lang: lang) {
                shareItem = ListShareItem(items: [url])
            } else {
                showFallback(t("Не получилось сделать ссылку: {error}", ["error": "bad_code"]))
            }
        // запрос ещё идёт и дойдёт в фоне — «не ответил» тут было бы неправдой
        case .slow: showFallback(t("Готовим ссылку…"))
        case .failed(.offline): showFallback(t("В офлайне ссылку не сделать"))
        case .failed(.signedOut): showFallback(t("Войди в аккаунт Sonar, чтобы делиться плейлистами"))
        case .failed(.timeout): showFallback(t("Сервер Sonar не ответил. Попробуй ещё раз чуть позже."))
        case let .failed(.server(why)): showFallback(t("Не получилось сделать ссылку: {error}", ["error": why]))
        }
    }

    private func showFallback(_ message: String) {
        if let fallback, !fallback.isEmpty {
            shareItem = ListShareItem(items: [fallback])
        } else {
            router.say(message)
        }
    }
}

private struct ListShareItem: Identifiable {
    let id = UUID()
    let items: [Any]
}
