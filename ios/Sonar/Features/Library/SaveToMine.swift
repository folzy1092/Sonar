import Foundation

/// «В мои плейлисты» и «Сохранить очередь» (COMMUNITY Э10) — как ПК `lib/save-mine.svelte.ts`: копия своим плейлистом
/// без подтверждения, тост с «Открыть». Имена и что брать из очереди — `PlaylistCopy` (правила общие с ПК).
@MainActor
enum SaveToMine {
    static let toastSeconds: Double = 4

    private static var names: [String] { PlaylistStore.shared.playlists.map(\.name) }

    private static func opener(_ id: String, _ open: @escaping (String) -> Void) -> Router.ToastAction {
        Router.ToastAction(label: t("Открыть")) { open(id) }
    }

    /// Скопировать можно только целиком. Размер сохранённого списка считаем после той же дедупликации, что в хранилище.
    private static func fits(_ tracks: [Track], preserveOccurrences: Bool = false, router: Router?) -> Bool {
        guard let limit = SonarDeep.myPlaylistLimit, tracks.count > limit,
              preserveOccurrences || Set(tracks.map(\.ref)).count > limit else { return true }
        let reason = t("В плейлисте поместится до {n} треков", ["n": String(limit)])
        if let router { router.say(reason) } else { DeepAccess.shared.refuse(reason) }
        return false
    }

    /// Простая копия: «<название> (копия)», занято — с номером.
    @discardableResult
    private static func plainCopy(name: String, tracks: [Track], preserveOccurrences: Bool = false, router: Router, open: @escaping (String) -> Void) -> String? {
        guard fits(tracks, preserveOccurrences: preserveOccurrences, router: router) else { return nil }
        let store = PlaylistStore.shared
        guard let id = store.create(name: PlaylistCopy.copyName(name, taken: names, word: t("копия")), tracks: tracks, preserveOccurrences: preserveOccurrences) else { return nil }
        router.say(t("Сохранено в мои плейлисты"), seconds: toastSeconds, actions: [opener(id, open)])
        return id
    }

    /// Одна кнопка ⊕. Свой плейлист, подборка, сет — всегда новая копия; сервис и ссылка (`source`) — один раз, второй —
    /// тост «Уже в твоих плейлистах» с «Открыть» и «Ещё копия». → id созданного плейлиста или nil.
    @discardableResult
    static func save(name: String, tracks: [Track], source: String? = nil, preserveOccurrences: Bool = false, router: Router, stillCurrent: @escaping @MainActor () -> Bool = { true }, open: @escaping (String) -> Void) -> String? {
        guard !tracks.isEmpty, stillCurrent() else { return nil }
        guard let source else { return plainCopy(name: name, tracks: tracks, preserveOccurrences: preserveOccurrences, router: router, open: open) }
        let store = PlaylistStore.shared
        if let have = store.playlist(source: source) {
            router.say(t("Уже в твоих плейлистах"), seconds: toastSeconds, actions: [
                opener(have.id, open),
                Router.ToastAction(label: t("Ещё копия")) {
                    guard stillCurrent() else { return }
                    plainCopy(name: name, tracks: tracks, router: router, open: open)
                },
            ])
            return nil
        }
        guard fits(tracks, router: router) else { return nil }
        let copy = PlaylistCopy.copyName(name, taken: names, word: t("копия"))
        guard let id = store.create(name: copy, tracks: tracks, sourceRef: source) else { return nil }
        router.say(t("Сохранено в мои плейлисты"), seconds: toastSeconds, actions: [opener(id, open)])
        return id
    }

    /// «Сохранить очередь»: вся сессия в порядке игры, имя «<откуда> · 1 дек». Из шторки очереди тост `Router` не виден
    /// (он под листом) — там `router == nil`, и шторка показывает «Очередь сохранена · Открыть» сама.
    @discardableResult
    static func saveQueue(engine: PlaybackEngine, router: Router?, open: @escaping (String) -> Void = { _ in }) -> String? {
        let list = PlaylistCopy.queueTracks(engine.tracks, order: engine.order, ref: \.ref)
        guard !list.isEmpty, fits(list, router: router) else { return nil }
        let context: String? = engine.isWave ? "wave" : engine.isMix ? "mix:" : nil
        let from = switch PlaylistCopy.origin(context: context, title: engine.contextTitle) {
        case .wave: "Sonar Mix"
        case let .mix(title): t(title) // название подборки в движке — ключ строки («Для вас»)
        case .queue: t("Очередь")
        }
        let name = PlaylistCopy.freeName(PlaylistCopy.queueName(from, date: Date(), locale: currentLang().locale), taken: names)
        guard let id = PlaylistStore.shared.create(name: name, tracks: list) else { return nil }
        router?.say(t("Очередь сохранена"), seconds: toastSeconds, actions: [opener(id, open)])
        return id
    }
}
