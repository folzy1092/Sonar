import Foundation

/// Уведомление — подпись события. Для воспроизведения используем только
/// свежую доступную запись, проверенную до отправки ответа.
enum InboxDelivery {
    enum Failure: Error { case unavailable, unexpected }

    static func matches(_ event: InboxItem, _ row: InboxItem?) -> Bool {
        guard let row else { return false }
        return event.id == row.id && event.kind == row.kind && event.createdAt == row.createdAt &&
            event.from.username == row.from.username && event.track?.ref == row.track?.ref
    }

    @MainActor
    static func answer(_ item: InboxItem, _ action: InboxAnswer,
                       current: () -> InboxItem?,
                       resolve: (String) async -> Track?,
                       post: () async throws -> (item: InboxItem, repeated: Bool),
                       accept: (InboxItem) -> Void,
                       enqueue: (Track, Bool) -> Void) async throws {
        func valid() -> Bool {
            guard !Task.isCancelled, let row = current() else { return false }
            return matches(item, row) && row.answer == nil
        }
        guard item.kind == "suggestion", item.answer == nil, let card = item.track, valid() else { return }
        var track: Track?
        if action != .no {
            let found = await resolve(card.ref)
            guard valid() else { return }
            guard let found, found.ref == card.ref, found.available else { throw Failure.unavailable }
            track = found
        }
        let result = try await post()
        guard !Task.isCancelled, let latest = current(), matches(item, latest),
              latest.answer == nil || latest.answer == action.rawValue else { return }
        guard matches(item, result.item), result.item.answer == action.rawValue else { throw Failure.unexpected }
        accept(result.item)
        if let track, !result.repeated { enqueue(track, action == .next) }
    }
}
