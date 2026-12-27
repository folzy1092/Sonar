import Foundation

/// «Живая» ссылка на свой плейлист Sonar (решение владельца 2026-12-07): после «Поделиться» любая правка плейлиста
/// тихо переотправляет снимок тем же `POST /api/share` с `source: pl:<id>` — сервер отдаёт тот же код и перезаписывает
/// состав. Как ПК `lib/list-share-live.svelte.ts` (**менять в обоих местах**): множество расшаренных id в
/// `sonar.shared_lists` (до 500), тишина 3 с после последней правки, пустое тело не шлём (ссылку не затираем
/// пустотой), ошибка — только в журнал, без тостов. Офлайн или без входа — id уходит в очередь в памяти
/// (`pending`), `flushPending()` переотправляет её, когда приходит синк (`PlaylistStore.applySynced`) или открывается
/// сессия (`AccountStore`). Правка с другого устройства (`applySynced`) тоже зовёт `edited`; тело, равное последнему
/// отправленному, не шлём. Выход из аккаунта — `clear()`. Запрос — тот же `APIClient` через
/// `ShareLinkClient.listCode`, что и кнопка «Поделиться».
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
    /// Плейлисты, которые не ушли из-за офлайна или выхода из аккаунта (только в памяти).
    private var pending: Set<String> = []
    /// Последнее успешно отправленное тело по id (только в памяти): такое же — не шлём.
    private var lastSent: [String: JSONValue] = [:]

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
        pending.remove(id)
        lastSent[id] = nil
        guard let at = ids.firstIndex(of: id) else { return }
        ids.remove(at: at)
        persist()
    }

    /// Выход из аккаунта: чужие ссылки новому входу не нужны — множество, очередь, таймеры, последние тела и ключ в
    /// `UserDefaults` чистим целиком.
    func clear() {
        for task in timers.values { task.cancel() }
        timers = [:]
        ids = []
        pending = []
        lastSent = [:]
        defaults.removeObject(forKey: Self.storageKey)
    }

    /// Вернулась сеть или вход (синк пришёл, сессия открылась): пропущенные раньше плейлисты уходят снова — через тот же
    /// `edited`, то есть после паузы и без дублей.
    func flushPending() {
        guard !pending.isEmpty else { return }
        let waiting = pending
        pending = []
        for id in waiting { edited(id) }
    }

    private func persist() {
        ids = Array(ids.suffix(ListShare.sharedLimit))
        defaults.set(ListShare.encodeShared(ids), forKey: Self.storageKey)
    }

    private func resend(_ id: String) async {
        guard ids.contains(id) else { return }
        // без сети или без входа — не теряем: уйдёт, когда придёт синк или откроется сессия (`flushPending`)
        if OfflineFlag.isOn || !AccountStore.shared.signedIn {
            pending.insert(id)
            return
        }
        guard let list = PlaylistStore.shared.playlist(id) else { return }
        // в плейлисте не осталось треков сервисов — ссылку не затираем пустотой
        guard let body = ListShare.body(kind: "playlist", name: list.name, tracks: list.tracks, playlistID: id) else { return }
        // тот же снимок уже ушёл — повторно не шлём
        if lastSent[id] == body { return }
        let stamp = AccountStore.shared.sessionStamp
        let result = await ShareLinkClient.listCode(body: body, intent: .update)
        guard stamp == AccountStore.shared.sessionStamp else { return }
        switch result {
        case .success:
            // пока шёл запрос, плейлист могли забыть или выйти из аккаунта
            if ids.contains(id) { lastSent[id] = body }
        case let .failure(why):
            if why == .offline || why == .signedOut, ids.contains(id) { pending.insert(id) }
            NSLog("ListShareLive: снимок плейлиста не отправился (%@)", String(describing: why))
        }
    }
}
