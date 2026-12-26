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
            guard let c = URLComponents(url: url, resolvingAgainstBaseURL: false),
                  c.user == nil, c.password == nil, c.port == nil, c.query == nil, c.fragment == nil,
                  c.percentEncodedPath.hasPrefix("/") else { return nil }
            // Existing iOS notifications may percent-encode the single service separator.
            // Decode only the separator; service and ID still have to match the strict public-ref grammar.
            let ref = String(c.percentEncodedPath.dropFirst()).replacingOccurrences(of: "%3A", with: ":", options: .caseInsensitive)
            let parts = ref.split(separator: ":", maxSplits: 1)
            guard parts.count == 2, parts.joined(separator: ":") == ref,
                  ShareLinkCodec.validID(String(parts[0]), String(parts[1])) else { return nil }
            self = .track(ref)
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
        if !InstalledBuildAccess.shared.permitsUse {
            if case let .auth(code) = link { AccountStore.shared.handleAuthLink(code) }
            return
        }
        let previous = opening
        previous?.cancel()
        switch link {
        case let .album(ref):
            router.push(.album(ref: ref, title: ""), on: chrome.tab, chrome: chrome)
        case let .track(ref):
            let owner = AccountStore.shared.user?.id
            let engine = PlaybackEngine.shared
            let intent = engine.intentGeneration
            opening = Task { @MainActor in
                // Finish any rollback before inspecting the current queue. A superseded
                // provisional track is not an already-playing recording for this click.
                await previous?.value
                guard !Task.isCancelled, owner == AccountStore.shared.user?.id, intent == engine.intentGeneration else { return }
                let local = OfflineMode.shared
                let known = local.isOn ? local.availableTracks.first(where: { $0.ref == ref }) :
                    (engine.tracks.first { $0.ref == ref && $0.available } ?? ReleaseNotifier.shared.track(ref))
                let track: Track?
                if let known { track = known }
                else if !local.isOn { track = await MusicCore.shared.track(ref: ref) }
                else { track = nil }
                guard !Task.isCancelled, owner == AccountStore.shared.user?.id, intent == engine.intentGeneration else { return }
                if let track, track.ref == ref, track.available, engine.sharedSessionProtected {
                    router.showMenu(track); return
                }
                let same = engine.current?.ref == ref
                let prepared: PlaybackEngine.SharedItem?
                if !same, let track, track.ref == ref, track.available, !Task.isCancelled {
                    prepared = try? await engine.prepareShared(track)
                } else { prepared = nil }
                guard !Task.isCancelled, owner == AccountStore.shared.user?.id, intent == engine.intentGeneration else { return }
                guard let track, track.ref == ref, track.available,
                      (same && engine.current?.ref == ref) || (prepared != nil && (!local.isOn || prepared?.local == true)) else {
                    router.say(t("Не получилось открыть трек: подключи сервис, откуда им поделились"))
                    return
                }
                if engine.sharedSessionProtected { router.showMenu(track); return }
                if engine.current?.ref != ref {
                    guard let prepared, await engine.playShared(track, prepared: prepared, context: t("Поделились")) else {
                        if !Task.isCancelled, owner == AccountStore.shared.user?.id, intent == engine.intentGeneration { router.say(t("Трек не найден")) }
                        return
                    }
                } else if !engine.isPlaying && !engine.isLoading { engine.userResume() }
                guard !Task.isCancelled, owner == AccountStore.shared.user?.id, engine.current?.ref == ref else { return }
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
