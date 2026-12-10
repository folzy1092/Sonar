import Foundation

/// Что показывает карточка «Синхронизация» в Общих настройках: вошёл ли, идёт ли обмен, чем кончился последний и
/// не осталось ли своего неотправленного. «Готово» — только когда всё своё ушло к нужной цели (последний обмен был с
/// ней же и ничего не осталось). Чистая логика, без обращений к хранилищам.
enum SyncCardState: Equatable, Sendable {
    case signedOut
    case syncing
    case failed(String)
    /// Файл лайков или плейлистов на телефоне не разобрался: они не синхронизируются, пока его не починят.
    case storageBroken
    /// Вошёл, а обмениваться не с кем: сервер выключен или офлайн-режим, и ПК по Wi‑Fi не привязан.
    case noTarget
    /// Свои правки ещё не ушли (ждут обмена), а ошибки нет.
    case pending(Int)
    case never
    /// Последний обмен с сервером Sonar.
    case done(Date)
    /// Последний обмен с ПК по Wi‑Fi (сервер не используется).
    case doneLan(Date)

    /// `target` — с кем синкаемся сейчас, `lastTarget` — с кем был последний обмен: если они разные, прошлое «готово»
    /// про другую цель не считается. ПК по Wi‑Fi идёт и без входа в аккаунт.
    static func of(signedIn: Bool, syncing: Bool, lastSyncAt: Date?, lastError: String?,
                   pending: Int, target: SyncTarget, lastTarget: SyncTarget, storageBroken: Bool) -> SyncCardState {
        if case .lan = target {} else if !signedIn { return .signedOut }
        if syncing { return .syncing }
        if let lastError, !lastError.isEmpty { return .failed(lastError) }
        if storageBroken { return .storageBroken }
        if target == .none { return .noTarget }
        if pending > 0 { return .pending(pending) }
        guard let lastSyncAt, lastTarget == target else { return .never }
        if case .lan = target { return .doneLan(lastSyncAt) }
        return .done(lastSyncAt)
    }

    /// «Синхронизировать сейчас» доступна, когда есть с кем и обмен не идёт.
    var canSyncNow: Bool {
        switch self {
        case .signedOut, .syncing, .noTarget: false
        case .failed, .storageBroken, .pending, .never, .done, .doneLan: true
        }
    }

    /// После этого состояния уместна сводка «↑N ↓M» последнего обмена.
    var isDone: Bool {
        switch self {
        case .done, .doneLan: true
        default: false
        }
    }
}
