import Foundation

/// «Продолжить с …» очередью (ROADMAP «Передать очередь на другое устройство»): другое устройство шлёт серверу окно
/// очереди — до 200 ref вокруг текущего (`NowPush.swift` / ПК `now_push.rs`) и её полную длину `queue_total`.
/// Здесь — чистые правила: какие ref берём, как собрать треки из карточек и сколько осталось за окном.
/// Зеркало ПК `windows/src/lib/queue-handoff.ts` — **правила менять в обоих местах**.
enum QueueHandoff {
    /// Больше окна сервер и не пришлёт (`QUEUE_MAX` в `now_push.rs`).
    static let max = 200

    struct Plan: Equatable {
        var refs: [String]
        /// Где в `refs` текущий трек.
        var index: Int
        /// Сколько треков очереди за окном — «и ещё N треков».
        var more: Int
    }

    /// Окно очереди из чужого состояния. Окно битое (нет списка, индекс мимо, на индексе не текущий трек, пустой
    /// ref) — один текущий трек: лучше честно продолжить его, чем начать чужую очередь не с того места.
    /// `queue == nil` — списка нет или в нём не только строки (это решает разбор ответа).
    static func plan(ref: String, queue: [String]?, queueIndex: Int?, queueTotal: Int?) -> Plan {
        let one = Plan(refs: [ref], index: 0, more: 0)
        guard let full = queue, let index = queueIndex else { return one }
        let refs = Array(full.prefix(max))
        guard index >= 0, index < refs.count, refs[index] == ref, refs.allSatisfy({ !$0.isEmpty }) else { return one }
        let total = queueTotal.flatMap { $0 >= 0 ? $0 : nil } ?? refs.count
        return Plan(refs: refs, index: index, more: Swift.max(0, total - refs.count))
    }

    /// Чьи карточки дотягивать у сервиса: без названия и такие, что сервис умеет (`sc:` / `ym:`), без повторов.
    /// Порядок — от текущего трека вперёд, потом то, что было до него.
    static func missingRefs(_ plan: Plan, titled: Set<String>) -> [String] {
        let ordered = plan.refs[plan.index...] + plan.refs[..<plan.index]
        var seen = Set<String>()
        return ordered.filter { !titled.contains($0) && TrackBackfill.supported($0) && seen.insert($0).inserted }
    }

    /// Очередь треков по порядку окна: ref без карточки с названием выпадает, текущий трек остаётся всегда
    /// (`current` — его карточка из состояния). Индекс пересчитан.
    static func assemble(_ plan: Plan, cards: [String: Track], current: Track) -> (tracks: [Track], index: Int) {
        var tracks: [Track] = []
        var index = 0
        for (i, ref) in plan.refs.enumerated() {
            let card = cards[ref].flatMap { $0.title.isEmpty ? nil : $0 }
            if i == plan.index {
                index = tracks.count
                tracks.append(card ?? current)
            } else if let card {
                tracks.append(card)
            }
        }
        return (tracks, index)
    }
}
