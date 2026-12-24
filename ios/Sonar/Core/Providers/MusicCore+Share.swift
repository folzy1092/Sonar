import Foundation

/// «Поделиться» (docs/SPACE_SHARE_PROMPT.md §3): тот же трек в YouTube, SoundCloud и Яндексе для ссылки на сайт.
/// Как `services/share.rs` на ПК: пара из памяти резерва или поиск теми же клиентами, всё параллельно,
/// не дольше `shareTimeout` — не успели, делимся тем, что есть.
extension MusicCore {
    struct ShareTwins: Sendable, Equatable {
        /// Ключ сервиса → ref найденного трека и ссылка на него.
        var refs: [String: String] = [:]
        var urls: [String: String] = [:]
        /// SoundCloud (свой или двойник) играется целиком, а не Go+-отрывком.
        var scFull = false
    }

    static let shareTimeout: Duration = .seconds(4)
    private static let shareLookIn: [ServiceID] = [.yt, .sc, .ym]

    func shareTwins(for track: Track) async -> ShareTwins {
        guard !OfflineFlag.isOn, let from = ServiceRegistry.service(of: track.ref), from != .local else { return ShareTwins() }
        return await withTaskGroup(of: ShareTwins?.self) { group in
            group.addTask { await self.findShareTwins(track, from: from) }
            group.addTask {
                try? await Task.sleep(for: Self.shareTimeout)
                return nil
            }
            let first = await group.next() ?? nil
            group.cancelAll()
            return first ?? ShareTwins()
        }
    }

    private func findShareTwins(_ track: Track, from: ServiceID) async -> ShareTwins {
        var out = ShareTwins()
        let wanted = await fallbackMatch(ref: track.ref, meta: track)
        await withTaskGroup(of: (ServiceID, Track?, String?).self) { group in
            for svc in Self.shareLookIn where svc != from {
                group.addTask { await self.shareTwin(track.ref, wanted: wanted, in: svc) }
            }
            for await (svc, found, known) in group {
                if let found {
                    out.refs[svc.rawValue] = found.ref
                    if let url = found.url { out.urls[svc.rawValue] = url }
                } else if let known {
                    out.refs[svc.rawValue] = known
                }
            }
        }
        let sc = from == .sc ? track.ref : out.refs["sc"]
        if let sc { out.scFull = await soundCloudIsFull(sc) }
        return out
    }

    /// Двойник в `service`: известная пара (только ref) или поиск (трек со ссылкой — нужен путь SoundCloud).
    private func shareTwin(_ ref: String, wanted: TrackMatch?, in service: ServiceID) async -> (ServiceID, Track?, String?) {
        if let known = aliases[ref]?[service] { return (service, nil, known) }
        guard canSearch(service), let wanted, let target = Service(id: service) else { return (service, nil, nil) }
        for query in wanted.queries {
            guard let candidates = try? await search(query, in: target, limit: Self.aliasSearchLimit) else { continue }
            if let match = wanted.best(candidates, reuploads: service == .sc) {
                aliases[ref, default: [:]][service] = .some(match.ref)
                if let url = match.url, !url.isEmpty { aliasURLs[match.ref] = url }
                return (service, match, nil)
            }
        }
        return (service, nil, nil)
    }

    /// Трек SoundCloud целиком: не `BLOCK`, не `SNIP` и не обрезанный поток. Не узнали — «нет».
    private func soundCloudIsFull(_ ref: String) async -> Bool {
        let id = String(ref.dropFirst("sc:".count))
        let json: JSONValue?
        if let cached = soundCloudRaw[ref] { json = cached } else { json = try? await withPublicSoundCloud { try await $0.trackJSON(id) } }
        guard let json else { return false }
        soundCloudRaw[ref] = json
        return json["policy"].string != "BLOCK" && !SoundCloud.isSnippet(json)
    }
}

extension MusicCore {
    /// Трек по ref — для `sonar://track/<ref>` со страницы сайта. Только точное совпадение источника и ID.
    func track(ref: String) async -> Track? {
        guard !OfflineFlag.isOn, let i = ref.firstIndex(of: ":") else { return nil }
        let id = String(ref[ref.index(after: i)...])
        switch ServiceRegistry.service(of: ref) {
        case .ym?:
            return try? await yandexClient().tracks([id]).first
        case .sc?:
            guard let json = try? await withPublicSoundCloud({ try await $0.trackJSON(id) }) else { return nil }
            soundCloudRaw[ref] = json
            return keep([json]).first
        case .sp?: return try? await SpotifyCore.shared.track(id)
        case .yt?: return try? await youTubeClient().sharedTrack(id)
        default:
            return nil
        }
    }
}

extension MusicCore {
    /// Треки по многим ref пачками (SoundCloud и Яндекс по 50) — для очереди «Продолжить с …». Прочие сервисы,
    /// промахи и ошибки — просто пропуск: очередь соберётся из того, что нашлось. В офлайне — пусто.
    func tracks(refs: [String]) async -> [String: Track] {
        guard !OfflineFlag.isOn else { return [:] }
        func ids(_ service: ServiceID) -> [String] {
            refs.filter { ServiceRegistry.service(of: $0) == service }.compactMap { ref in
                ref.firstIndex(of: ":").map { String(ref[ref.index(after: $0)...]) }
            }
        }
        var out: [String: Track] = [:]
        let ym = ids(.ym)
        if !ym.isEmpty, let client = try? yandexClient() {
            // Яндекс отвечает `ym:<id>`, а спрашивали, бывает, `ym:<id>:<альбом>` — кладём под спрошенный ref,
            // как `ym_key` в backfill.rs, иначе трек выпадет из очереди
            let asked = Dictionary(grouping: refs.filter { ServiceRegistry.service(of: $0) == .ym }, by: Self.ymKey)
            for start in stride(from: 0, to: ym.count, by: 50) {
                let found = (try? await client.tracks(Array(ym[start ..< min(start + 50, ym.count)]))) ?? []
                for track in found {
                    for ref in asked[Self.ymKey(track.ref)] ?? [track.ref] { out[ref] = track }
                }
            }
        }
        let sc = ids(.sc)
        if !sc.isEmpty, let raw = try? await withPublicSoundCloud({ try await $0.tracksJSON(sc) }) {
            for track in keep(raw) { out[track.ref] = track }
        }
        return out
    }

    /// `ym:123:456` → `ym:123`: id трека без альбома.
    nonisolated static func ymKey(_ ref: String) -> String {
        let parts = ref.split(separator: ":", maxSplits: 2, omittingEmptySubsequences: false)
        return parts.count > 2 ? "\(parts[0]):\(parts[1])" : ref
    }
}
