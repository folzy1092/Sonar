import Foundation

/// Ссылки `sonar://` (BOT.md, SPEC §4.5а):
/// - `sonar://play/liked|wave|quick|capsule` — кнопки виджета: включить Любимые, Sonar Mix, быстрый плейлист, капсулу дня;
/// - `sonar://auth/<code>` — вход с другого устройства (окно подтверждения, с сервером);
/// - `sonar://remote/pair?pc=…&code=…` — QR пульта с экрана ПК (Система → Пульт), `RemotePairLink`;
/// - `sonar://album/<ref>` — уведомление «Новинки»: страница альбома;
/// - `sonar://track/<ref>` — уведомление «Новинки» (трек из ленты, `ReleaseNotifier`) или «Открыть в Sonar» на
///   странице трека сайта (`try-sonar.ru/t/#…`): трек находится по ref и играет;
/// - `sonar://user/<username>` — профиль слушателя («Добавить в друзья» с сайта, этап 4);
/// - `sonar://playlist/<код>` — «Открыть в Sonar» на странице плейлиста или альбома сайта (`try-sonar.ru/p/<код>`);
/// - `sonar://room/<id>` — приглашение в комнату из сообщений (docs/ROOMS.md); пока только узнаём — приглашение открывается карточкой в чате.
enum DeepLink: Equatable {
    case track(String)
    case album(String)
    case auth(String)
    case user(String)
    case room(String)
    case playlist(String)
    case play(PlayTarget)
    case remotePair(RemotePairLink)

    @MainActor private static var opening: Task<Void, Never>?

    init?(_ url: URL) {
        guard url.scheme?.lowercased() == "sonar", let host = url.host()?.lowercased() else { return nil }
        let value = url.pathComponents.dropFirst().joined(separator: "/")
        guard !value.isEmpty else { return nil }
        switch host {
        case "track":
            let parts = value.split(separator: ":", maxSplits: 1)
            guard parts.count == 2, parts.joined(separator: ":") == value, ShareLinkCodec.validID(String(parts[0]), String(parts[1])),
                  let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
                  components.user == nil, components.password == nil, components.port == nil,
                  components.query == nil, components.fragment == nil, components.percentEncodedPath == "/" + value
            else { return nil }
            self = .track(value)
        case "album": self = .album(value)
        case "auth": self = .auth(value)
        case "user": self = .user(value)
        case "room": self = .room(value)
        case "playlist":
            guard ShareLinkCodec.validCode(value) else { return nil }
            self = .playlist(value)
        case "remote":
            guard let link = RemotePairLink(url) else { return nil }
            self = .remotePair(link)
        case "play":
            guard let target = PlayTarget(rawValue: value.lowercased()) else { return nil }
            self = .play(target)
        default: return nil
        }
    }

    @MainActor
    static func handle(_ url: URL, router: Router, chrome: ChromeState) {
        guard let link = DeepLink(url) else { return }
        opening?.cancel()
        opening = nil
        switch link {
        case let .album(ref):
            router.push(.album(ref: ref, title: ""), on: chrome.tab, chrome: chrome)
        case let .track(ref):
            let owner = AccountStore.shared.user?.id
            opening = Task { @MainActor in
                let engine = PlaybackEngine.shared
                let local = OfflineMode.shared
                let known = local.isOn ? local.availableTracks.first(where: { $0.ref == ref }) :
                    (engine.tracks.first { $0.ref == ref && $0.available } ?? ReleaseNotifier.shared.track(ref))
                let track: Track?
                if let known { track = known }
                else if !local.isOn { track = await MusicCore.shared.track(ref: ref) }
                else { track = nil }
                // Only commit the handoff after resolving playable audio or confirming a local copy.
                var ready = false
                if let track, track.ref == ref, track.available, !Task.isCancelled {
                    if local.isAvailable(ref) || engine.current?.ref == ref { ready = true }
                    else if !local.isOn {
                        ready = (try? await MusicCore.shared.playable(track, pin: LibraryStore.shared.source(for: ref))) != nil
                    }
                }
                guard !Task.isCancelled, owner == AccountStore.shared.user?.id else { return }
                guard ready, let track, !local.isOn || local.isAvailable(ref) else {
                    router.say(t("Не получилось открыть трек: подключи сервис, откуда им поделились"))
                    return
                }
                if engine.current?.ref != ref {
                    engine.play([track], at: 0, context: t("Поделились"), tapped: true)
                } else if !engine.isPlaying { engine.resume() }
                router.trackMenu = nil
                router.playerOpen = true
            }
        case let .auth(code):
            // вход с другого устройства / из бота — окно подтверждения (работает, только когда включён сервер)
            AccountStore.shared.handleAuthLink(code)
        case let .play(target):
            Task { await QuickPlay.start(target) }
        case let .remotePair(link):
            RemoteControl.shared.pair(link)
        case let .user(name):
            guard FriendsCore.validNick(name) else { return }
            router.push(.user(username: FriendsCore.cleanNick(name)), on: chrome.tab, chrome: chrome)
        case let .playlist(code):
            router.push(.sharedList(code: code), on: chrome.tab, chrome: chrome)
        default:
            break
        }
    }
}
