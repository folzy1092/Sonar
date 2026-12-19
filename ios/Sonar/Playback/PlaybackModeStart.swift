import Foundation

/// У Mix и «В темпе трека» одна будущая очередь. Право на её замену даёт последнее явное нажатие,
/// даже если отменённый сетевой вызов вернул результат позже. Пауза, перемотка и догрузка очереди
/// не забирают право. Уже играющий список не меняется, пока победивший режим не подготовлен.
@MainActor
final class PlaybackModeStart {
    enum Kind { case wave, tempo }
    struct Ticket: Equatable {
        fileprivate let kind: Kind
        fileprivate let id: UUID
    }
    private var current: Ticket?
    private var task: Task<Void, Never>?

    func begin(_ kind: Kind, operation: @escaping @MainActor (Ticket) async -> Void) {
        task?.cancel()
        let ticket = Ticket(kind: kind, id: UUID())
        current = ticket
        task = Task { @MainActor [weak self] in
            guard let self, self.owns(ticket) else { return }
            await operation(ticket)
            _ = self.finish(ticket)
        }
    }

    func owns(_ ticket: Ticket) -> Bool { current == ticket }

    /// Отпустить перед успешным play(), чтобы обычная очистка не отменяла саму выигравшую задачу.
    @discardableResult
    func finish(_ ticket: Ticket) -> Bool {
        guard owns(ticket) else { return false }
        current = nil
        task = nil
        return true
    }

    func cancel(_ kind: Kind) {
        guard current?.kind == kind else { return }
        let old = task
        current = nil
        task = nil
        old?.cancel()
    }
}
