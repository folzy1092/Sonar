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
    case moment(TrackMoment)
    case album(String)
    case auth(String)
    case user(String)
    case room(String)
    case playlist(String)
    case play(PlayTarget)
    case remotePair(RemotePairLink)

    @MainActor private static var opening: Task<Void, Never>?

    @MainActor static func cancelOpening() { opening?.cancel() }

    init?(_ url: URL) {
        if url.scheme?.lowercased() == "https", let code = ListShare.code(from: url.absoluteString) {
            self = .playlist(code)
            return
        }
        guard url.scheme?.lowercased() == "sonar", let host = url.host()?.lowercased() else { return nil }
        let value = url.pathComponents.dropFirst().joined(separator: "/")
        guard !value.isEmpty else { return nil }
        switch host {
        case "track", "album", "user":
            guard let c = URLComponents(url: url, resolvingAgainstBaseURL: false),
                  c.user == nil, c.password == nil, c.port == nil, c.fragment == nil,
                  c.percentEncodedPath.hasPrefix("/") else { return nil }
            // В уведомлениях разделитель сервиса может быть закодирован.
            var ref = String(c.percentEncodedPath.dropFirst()).replacingOccurrences(of: "%3A", with: ":", options: .caseInsensitive)
            if host == "user" {
                guard c.query == nil, FriendsCore.validNick(ref) else { return nil }
                self = .user(ref)
                return
            }
            // Ранние уведомления о релизах Яндекса использовали два прежних разделителя.
            // Оба ведут к каноническому альбому, ID проверяем тем же способом ниже.
            if host == "album" {
                for legacy in ["ym-album:", "ym:album:"] where ref.hasPrefix(legacy) {
                    ref = "ymalb:" + ref.dropFirst(legacy.count)
                }
            }
            let parts = ref.split(separator: ":", omittingEmptySubsequences: false)
            guard parts.count == 2 else { return nil }
            let prefix = String(parts[0]), id = String(parts[1])
            if host == "album" {
                guard c.query == nil, let service = ServiceRegistry.parse(ref: ref),
                      service.kind == .album, service.info.implemented else { return nil }
                if service.info.id == .yt {
                    guard id.wholeMatch(of: #/[A-Za-z0-9_-]{1,256}/#) != nil else { return nil }
                } else if !ShareLinkCodec.validID(service.info.id.rawValue, id) { return nil }
                self = .album(ref)
            } else if let query = c.percentEncodedQuery {
                let raw = "sonar://track/\(ref)?\(query)"
                guard let moment = TrackMoment.parse(raw).first, moment.link == raw else { return nil }
                self = .moment(moment)
            } else {
                guard ShareLinkCodec.validID(prefix, id) else { return nil }
                self = .track(ref)
            }
        case "auth": self = .auth(value)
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
        case .track, .moment:
            let ref: String
            let moment: TrackMoment?
            switch link {
            case let .track(id): ref = id; moment = nil
            case let .moment(point): ref = point.ref; moment = point
            default: return
            }
            let account = AccountStore.shared
            let owner = account.user?.id
            let stamp = account.sessionStamp
            let local = OfflineMode.shared
            let offlineRevision = local.revision
            let engine = PlaybackEngine.shared
            let intent = engine.intentGeneration
            opening = Task { @MainActor in
                // Finish any rollback before inspecting the current queue. A superseded
                // provisional track is not an already-playing recording for this click.
                @MainActor func validSession() -> Bool {
                    !Task.isCancelled && owner == account.user?.id && stamp == account.sessionStamp &&
                        offlineRevision == local.revision && account.banned == nil && InstalledBuildAccess.shared.permitsUse
                }
                await previous?.value
                guard validSession(), intent == engine.intentGeneration else { return }
                let known = local.isOn ? local.availableTracks.first(where: { $0.ref == ref }) :
                    (engine.tracks.first { $0.ref == ref && $0.available } ?? ReleaseNotifier.shared.track(ref))
                let track: Track?
                if let known { track = known }
                else if !local.isOn { track = await MusicCore.shared.track(ref: ref) }
                else { track = nil }
                guard validSession(), intent == engine.intentGeneration else { return }
                if let track, track.ref == ref, track.available, engine.sharedSessionProtected {
                    router.showMenu(track); return
                }
                let same = engine.current?.ref == ref
                var prepared: PlaybackEngine.SharedItem?
                if !same, let track, track.ref == ref, track.available, !Task.isCancelled {
                    prepared = try? await engine.prepareShared(track)
                } else { prepared = nil }
                guard validSession(), intent == engine.intentGeneration else { return }
                guard let track, track.ref == ref, track.available,
                      (same && engine.current?.ref == ref) || (prepared != nil && (!local.isOn || prepared?.local == true)) else {
                    router.say(t("Не получилось открыть трек: подключи сервис, откуда им поделились"))
                    return
                }
                if engine.sharedSessionProtected { router.showMenu(track); return }
                if let moment {
                    if same {
                        guard engine.seekSharedMoment(moment) else {
                            router.say(t("Версия или длительность трека отличается"))
                            return
                        }
                    } else {
                        prepared = await prepared?.positioned(for: moment, metadataMs: track.durationMs)
                        guard validSession(), intent == engine.intentGeneration else { return }
                        guard prepared != nil else {
                            router.say(t("Версия или длительность трека отличается"))
                            return
                        }
                    }
                }
                if !same {
                    guard let prepared, await engine.playShared(track, prepared: prepared, context: t("Поделились")) else {
                        if validSession(), intent == engine.intentGeneration { router.say(t("Трек не найден")) }
                        return
                    }
                } else if !engine.isPlaying && !engine.isLoading { engine.userResume() }
                guard validSession(), engine.current?.ref == ref else { return }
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
