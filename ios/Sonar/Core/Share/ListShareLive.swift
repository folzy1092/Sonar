import Foundation

/// «Живая» ссылка на свой плейлист Sonar (решение владельца 2026-12-07): после «Поделиться» любая правка плейлиста
/// тихо переотправляет снимок тем же `POST /api/share` с `source: pl:<id>` — сервер отдаёт тот же код и перезаписывает
/// состав. Как ПК `lib/list-share-live.svelte.ts` (**менять в обоих местах**): множество расшаренных id в
/// `sonar.shared_lists` (до 500), тишина 3 с после последней правки, офлайн или без входа — пропуск, пустое тело
/// не шлём (ссылку не затираем пустотой), ошибка — только в журнал, без тостов. Запрос — тот же `APIClient`
/// через `ShareLinkClient.listCode`, что и кнопка «Поделиться».
@MainActor
final class ListShareLive {
    static let shared = ListShareLive()

    /// Ключ в `UserDefaults` — тот же, что `localStorage` на ПК.
    nonisolated static let storageKey = "sonar.shared_lists"
    /// Тишина после последней правки, после которой снимок уходит на сервер.
    nonisolated static let resendDelay: Duration = .seconds(3)

    private let defaults: UserDefaults
    private let delay: Duration
    private var ids: [String]
    private var timers: [String: Task<Void, Never>] = [:]

    init(defaults: UserDefaults = .standard, delay: Duration = ListShareLive.resendDelay) {
        self.defaults = defaults
        self.delay = delay
        ids = ListShare.parseShared(defaults.string(forKey: Self.storageKey))
    }

    func isShared(_ id: String) -> Bool { ids.contains(id) }

    /// После успешного «Поделиться» (`source` тела — `pl:<id>`): дальше этот плейлист обновляет ссылку сам.
    func remember(source: String?) {
        guard let id = ListShare.playlistID(ofSource: source), !ids.contains(id) else { return }
        ids.append(id)
        persist()
    }

    /// Плейлист поменялся (треки, порядок, имя): если он расшарен — снимок уйдёт после паузы.
    func edited(_ id: String) {
        guard ids.contains(id) else { return }
        timers[id]?.cancel()
        let delay = delay
        timers[id] = Task { [weak self] in
            do { try await Task.sleep(for: delay) } catch { return }
            guard !Task.isCancelled else { return }
            self?.timers[id] = nil
            await self?.resend(id)
        }
    }

    /// Плейлист удалён: ссылку больше не обновляем.
    func forget(_ id: String) {
        timers[id]?.cancel()
        timers[id] = nil
        guard let at = ids.firstIndex(of: id) else { return }
        ids.remove(at: at)
        persist()
    }

    private func persist() {
        ids = Array(ids.suffix(ListShare.sharedLimit))
        defaults.set(ListShare.encodeShared(ids), forKey: Self.storageKey)
    }

    private func resend(_ id: String) async {
        guard ids.contains(id), !OfflineFlag.isOn, AccountStore.shared.signedIn,
              let list = PlaylistStore.shared.playlist(id) else { return }
        // в плейлисте не осталось треков сервисов — ссылку не затираем пустотой
        guard let body = ListShare.body(kind: "playlist", name: list.name, tracks: list.tracks, playlistID: id) else { return }
        if case let .failure(why) = await ShareLinkClient.listCode(body: body) {
            NSLog("ListShareLive: снимок плейлиста не отправился (%@)", String(describing: why))
        }
    }
}
